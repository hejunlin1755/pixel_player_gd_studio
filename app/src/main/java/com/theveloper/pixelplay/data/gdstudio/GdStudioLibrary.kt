package com.theveloper.pixelplay.data.gdstudio

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import com.theveloper.pixelplay.data.database.AlbumEntity
import com.theveloper.pixelplay.data.database.ArtistEntity
import com.theveloper.pixelplay.data.database.LyricsDao
import com.theveloper.pixelplay.data.database.LyricsEntity
import com.theveloper.pixelplay.data.database.MusicDao
import com.theveloper.pixelplay.data.database.SongArtistCrossRef
import com.theveloper.pixelplay.data.database.SongEntity
import com.theveloper.pixelplay.data.database.SourceType
import com.theveloper.pixelplay.data.database.toSong
import com.theveloper.pixelplay.data.model.ArtistRef
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import com.theveloper.pixelplay.utils.SidecarMedia
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Puts GD Studio results into the normal search box and saves a chosen track
 * on disk with its cover and lyrics.
 */
@Singleton
class GdStudioLibrary @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: GdStudioRepository,
    private val userPreferences: UserPreferencesRepository,
    private val musicDao: MusicDao,
    private val lyricsDao: LyricsDao,
    okHttpClient: OkHttpClient
) {
    val fallbackNotice = repository.fallbackNotice

    private val cacheLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()

    private val downloadClient = okHttpClient.newBuilder()
        .readTimeout(2, TimeUnit.MINUTES)
        .callTimeout(3, TimeUnit.MINUTES)
        .build()

    private val imageClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    enum class FillPart { INFO, COVER, LYRICS }

    suspend fun hasStored(song: Song, part: FillPart): Boolean = withContext(Dispatchers.IO) {
        when (part) {
            FillPart.INFO -> {
                val tags = readTagMap(song)
                listOf("TITLE", "ARTIST", "ALBUMARTIST", "ALBUM").any { !blankMeta(tags[it]) } || coverOnFile(song)
            }
            FillPart.COVER -> coverOnFile(song)
            FillPart.LYRICS -> lyricsOnFile(song)
        }
    }

    suspend fun applyFill(song: Song, track: Track, part: FillPart): String = withContext(Dispatchers.IO) {
        when (part) {
            FillPart.INFO -> fillInfo(song, track)
            FillPart.COVER -> fillCover(song, track)
            FillPart.LYRICS -> fillLyrics(song, track)
        }
    }

    /** Netease results only, the same single request the website makes. */
    suspend fun search(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val tracks = try {
            repository.search("netease", query, count = 20, apiOnly = true)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            repository.search("netease", query, count = 20)
        }
        return songsOf(tracks)
    }

    suspend fun searchOtherSources(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val tracks = coroutineScope {
            listOf("joox", "bilibili").map { source ->
                async(Dispatchers.IO) {
                    runCatching { repository.search(source, query, count = 10, apiOnly = true) }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
        return songsOf(tracks)
    }

    suspend fun withCovers(songs: List<Song>): List<Song> = attachCovers(songs)

    private suspend fun songsOf(tracks: List<Track>): List<Song> {
        val quality = userPreferences.gdCacheQualityFlow.first()
        val songs = mutableListOf<Song>()
        for (track in tracks.distinctBy { "${it.source}:${it.id}" }) {
            val songId = stableId("song:${track.source}:${track.id}")
            val saved = musicDao.getSongByIdOnce(songId)?.toSong()
            songs += saved ?: remoteSong(track, songId, quality)
        }
        return songs
    }

    private suspend fun attachCovers(songs: List<Song>): List<Song> = coroutineScope {
        val needed = songs.mapNotNull { song ->
            if (!song.albumArtUriString.isNullOrBlank()) return@mapNotNull null
            val ref = GdStudioApi.parseTrackUri(song.contentUriString) ?: return@mapNotNull null
            val pic = picIdOf(song)
            if (pic.isBlank()) null else ref.source to pic
        }.distinct()
        val covers = mutableMapOf<Pair<String, String>, String>()
        for (batch in needed.chunked(4)) {
            val found = batch.map { (source, pic) ->
                async {
                    (source to pic) to runCatching { repository.coverUrl(source, pic) }.getOrNull()
                }
            }.awaitAll()
            found.forEach { (key, url) ->
                if (!url.isNullOrBlank()) covers[key] = url
            }
        }
        songs.map { song ->
            if (!song.albumArtUriString.isNullOrBlank()) return@map song
            val ref = GdStudioApi.parseTrackUri(song.contentUriString) ?: return@map song
            val url = covers[ref.source to picIdOf(song)]
            if (url.isNullOrBlank()) song else song.copy(albumArtUriString = url)
        }
    }

    fun asPlayable(song: Song): Song {
        val ref = GdStudioApi.parseTrackUri(song.contentUriString) ?: return song
        val songId = stableId("song:${ref.source}:${ref.trackId}")
        if (song.id == songId.toString()) return song
        val artistName = song.artist.ifBlank { "未知歌手" }
        val albumName = song.album.ifBlank { "未知专辑" }
        val artistId = stableId("artist:$artistName")
        val albumId = stableId("album:$artistName:$albumName")
        return song.copy(
            id = songId.toString(),
            artistId = artistId,
            albumId = albumId,
            artists = listOf(ArtistRef(id = artistId, name = artistName, isPrimary = true))
        )
    }

    fun withQuality(song: Song, br: String): Song {
        val ref = GdStudioApi.parseTrackUri(song.contentUriString) ?: return song
        val pic = picIdOf(song)
        val uri = GdStudioApi.trackUri(ref.source, ref.trackId, ref.lyricId, br) +
            "&pic=${Uri.encode(pic)}"
        return song.copy(contentUriString = uri)
    }

    /** Keeps a favorite visible in the library before the audio is saved. */
    suspend fun remember(song: Song): Song = withContext(Dispatchers.IO) {
        val playable = asPlayable(song)
        val songId = playable.id.toLong()
        val existing = musicDao.getSongByIdOnce(songId)
        if (existing != null && isLibraryFile(existing.filePath)) {
            return@withContext existing.toSong()
        }
        val cache = playable.path.takeIf { isCacheFile(it) }?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        saveSong(
            song = playable,
            audio = cache,
            cover = null,
            lyrics = playable.lyrics,
            duration = playable.duration,
            contentUri = playable.contentUriString,
            parent = CLOUD_PARENT,
            sourceType = SourceType.LOCAL
        )
        playable
    }

    suspend fun findPlayable(song: Song): Song? = withContext(Dispatchers.IO) {
        val songId = asPlayable(song).id.toLongOrNull() ?: return@withContext null
        storedPlayable(songId)
    }

    suspend fun fileForPlayback(uriString: String): Uri? = withContext(Dispatchers.IO) {
        val ref = GdStudioApi.parseTrackUri(uriString) ?: return@withContext null
        val songId = stableId("song:${ref.source}:${ref.trackId}")
        storedPlayable(songId)?.let { ready ->
            val uri = com.theveloper.pixelplay.utils.MediaItemBuilder.playbackUri(ready)
            if (uri.scheme == "file" || uri.scheme == "content") return@withContext uri
        }
        val ready = ensureCached(
            Song(
                id = songId.toString(),
                title = "",
                artist = "",
                artistId = 0L,
                album = "",
                albumId = 0L,
                path = "",
                contentUriString = uriString,
                albumArtUriString = null,
                duration = 0L,
                mimeType = null,
                bitrate = null,
                sampleRate = null
            )
        )
        val uri = com.theveloper.pixelplay.utils.MediaItemBuilder.playbackUri(ready)
        uri.takeIf { it.scheme == "file" || it.scheme == "content" }
    }

    suspend fun discardCachedAudio(uriString: String) = withContext(Dispatchers.IO) {
        val ref = GdStudioApi.parseTrackUri(uriString) ?: return@withContext
        repository.forgetStream(ref.source, ref.trackId)
        val songId = stableId("song:${ref.source}:${ref.trackId}")
        findCachedAudio(songId, ref.br)?.delete()
    }

    suspend fun ensureCached(song: Song): Song = withContext(Dispatchers.IO) {
        val quality = userPreferences.gdCacheQualityFlow.first()
        val playable = withQuality(asPlayable(song), quality)
        val songId = playable.id.toLong()
        cacheLocks.getOrPut(songId) { Mutex() }.withLock {
        storedPlayable(songId)?.let { return@withContext it }
        val ready = playable.path.takeIf { isCacheFile(it) && cachedAtQuality(it, songId, quality) }?.let(::File)
        if (ready != null && playableAudio(ready)) {
            ready.setLastModified(System.currentTimeMillis())
            return@withContext playable
        }
        val ref = GdStudioApi.parseTrackUri(playable.contentUriString)
            ?: throw GdStudioException("无法识别这首歌")
        val directory = File(context.cacheDir, "gdstudio").apply { mkdirs() }
        val audioFile = findCachedAudio(songId, ref.br)?.takeIf { playableAudio(it) } ?: run {
            findCachedAudio(songId, ref.br)?.delete()
            val streamUrl = repository.streamUrl(ref.source, ref.trackId, ref.br)
                ?: throw GdStudioException("没有拿到音频地址")
            val created = File(directory, "$songId-${ref.br}${extensionOf(streamUrl, ref.br)}")
            try {
                download(streamUrl, created)
            } catch (error: Exception) {
                created.delete()
                repository.forgetStream(ref.source, ref.trackId)
                throw error
            }
            created
        }
        audioFile.setLastModified(System.currentTimeMillis())
        prunePlayCache(directory, audioFile)
        val coverFile = cacheCover(directory, songId, ref.source, picIdOf(playable))
        val lyrics = runCatching { repository.lyrics(ref.source, ref.lyricId) }.getOrNull()
        val duration = readDuration(audioFile)
        val existing = musicDao.getSongByIdOnce(songId)
        val cached = playable.copy(
            title = playable.title.ifBlank { existing?.title.orEmpty() },
            artist = playable.artist.ifBlank { existing?.artistName.orEmpty() },
            artistId = playable.artistId.takeIf { it > 0L } ?: existing?.artistId ?: 0L,
            album = playable.album.ifBlank { existing?.albumName.orEmpty() },
            albumId = playable.albumId.takeIf { it > 0L } ?: existing?.albumId ?: 0L,
            path = audioFile.absolutePath,
            albumArtUriString = coverFile?.let { Uri.fromFile(it).toString() }
                ?: playable.albumArtUriString
                ?: existing?.albumArtUriString,
            lyrics = lyrics ?: playable.lyrics ?: existing?.lyrics,
            duration = duration.takeIf { it > 0L } ?: existing?.duration ?: 0L,
            mimeType = mimeOf(audioFile)
        )
        if (existing != null) {
            saveSong(
                song = cached,
                audio = audioFile,
                cover = coverFile,
                lyrics = cached.lyrics,
                duration = cached.duration,
                contentUri = cached.contentUriString,
                parent = existing.parentDirectoryPath.ifBlank { CLOUD_PARENT },
                sourceType = existing.sourceType
            )
        }
        cached
        }
    }

    suspend fun downloadToMusic(song: Song): String = withContext(Dispatchers.IO) {
        val playable = asPlayable(song)
        val ref = GdStudioApi.parseTrackUri(playable.contentUriString) ?: return@withContext "这不是 GD 音乐台的歌"
        val songId = playable.id.toLong()

        cacheLocks.getOrPut(songId) { Mutex() }.withLock {
        val stored = musicDao.getSongByIdOnce(songId)
        val publishedUri = stored?.contentUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?.takeIf { it.scheme == "content" && canRead(it) }
        if (stored != null && publishedUri != null) {
            val cover = fetchCover(songId, ref.source, picIdOf(playable), playable.albumArtUriString)
            val lyrics = stored.lyrics?.takeIf { it.isNotBlank() }
                ?: runCatching { repository.lyrics(ref.source, ref.lyricId) }.getOrNull()
            val durableCover = keepCover(songId, cover)
            if (needsEmbeddedTags(publishedUri, lyrics)) {
                writeTags(publishedUri, playable.title, playable.artist, playable.album, lyrics, durableCover ?: cover, force = true)
                writeColumns(publishedUri, playable.title, playable.artist, playable.album)
            }
            val refreshed = stored.copy(
                title = playable.title.ifBlank { stored.title },
                artistName = playable.artist.ifBlank { stored.artistName },
                albumName = playable.album.ifBlank { stored.albumName },
                albumArtist = playable.artist.ifBlank { stored.albumArtist },
                lyrics = lyrics ?: stored.lyrics,
                albumArtUriString = durableCover?.let { Uri.fromFile(it).toString() } ?: stored.albumArtUriString
            )
            if (refreshed != stored) musicDao.insertSongs(listOf(refreshed))
            val audio = stored.filePath.takeIf { it.isNotBlank() }?.let(::File)
            return@withContext saveNote(
                lyricsSaved = audio?.let { publishLyrics(it, lyrics) } == true,
                coverSaved = audio?.let { publishCover(it, durableCover ?: cover) } == true,
                hadLyrics = !lyrics.isNullOrBlank(),
                hadCover = cover != null
            )
        }
        val privateCopy = stored?.filePath?.let(::File)
            ?.takeIf { it.isFile && it.length() > 0L && isLibraryFile(it.absolutePath) }
        val cachedAudio = privateCopy ?: findCachedAudio(songId, ref.br)
        val temp = File(context.cacheDir, "gdstudio").apply { mkdirs() }
        val staged = if (cachedAudio != null) {
            val ext = cachedAudio.extension.ifBlank { "mp3" }
            File(temp, "$songId-download-${System.nanoTime()}.$ext").also {
                cachedAudio.copyTo(it, overwrite = true)
            }
        } else {
            val streamUrl = repository.streamUrl(ref.source, ref.trackId, ref.br)
                ?: throw GdStudioException("没有拿到音频地址")
            File(temp, "$songId-download-${System.nanoTime()}${extensionOf(streamUrl, ref.br)}").also {
                download(streamUrl, it)
            }
        }
        try {
            prunePlayCache(temp, staged)
            val coverFile = fetchCover(songId, ref.source, picIdOf(playable), playable.albumArtUriString)
            val lyrics = runCatching { repository.lyrics(ref.source, ref.lyricId) }.getOrNull()
            val durableCover = keepCover(songId, coverFile)
            writeTags(staged, playable.title, playable.artist, playable.album, lyrics, durableCover ?: coverFile)
            val displayName = musicFileName(playable, staged.extension.ifBlank { "mp3" })
            val knownDuration = readDuration(staged)
            val published = publishToMusic(staged, displayName, playable, lyrics, durableCover ?: coverFile, knownDuration)
            val lyricsSaved = publishLyrics(published.file, lyrics)
            val coverSaved = publishCover(published.file, durableCover ?: coverFile)

            val duration = readDuration(published.uri)
            saveSong(
                song = playable,
                audio = published.file,
                cover = durableCover ?: coverFile,
                lyrics = lyrics,
                duration = duration,
                contentUri = published.uri.toString(),
                parent = published.file.parent?.takeIf { it.contains("GD音乐台") }
                    ?: "/storage/emulated/0/Music/GD音乐台",
                sourceType = SourceType.LOCAL
            )
            saveNote(lyricsSaved, coverSaved, !lyrics.isNullOrBlank(), coverFile != null)
        } finally {
            staged.delete()
        }
        }
    }

    private data class PublishedSong(val uri: Uri, val file: File)

    private fun publishToMusic(
        source: File,
        displayName: String,
        song: Song,
        lyrics: String?,
        cover: File?,
        durationMs: Long
    ): PublishedSong {
        val resolver = context.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.TITLE, song.title)
            put(MediaStore.Audio.Media.ARTIST, song.artist)
            put(MediaStore.Audio.Media.ALBUM, song.album)
            put(MediaStore.Audio.Media.ALBUM_ARTIST, song.artist)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeOf(source))
            put(MediaStore.Audio.Media.RELATIVE_PATH, "$MUSIC_FOLDER/")
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
            if (durationMs > 0L) put(MediaStore.Audio.Media.DURATION, durationMs)
        }
        val uri = resolver.insert(collection, values) ?: throw GdStudioException("无法保存到 Music 文件夹")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: throw GdStudioException("无法保存到 Music 文件夹")
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        writeTags(uri, song.title, song.artist, song.album, lyrics, cover)
        writeColumns(uri, song.title, song.artist, song.album)
        val path = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        val file = File(path ?: "/storage/emulated/0/$MUSIC_FOLDER/$displayName")
        return PublishedSong(uri, file)
    }

    private fun musicFileName(song: Song, extension: String): String {
        val raw = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" - ")
        val safe = raw.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().take(80).ifBlank { song.id }
        return "$safe.$extension"
    }

    private fun saveNote(lyricsSaved: Boolean, coverSaved: Boolean, hadLyrics: Boolean, hadCover: Boolean): String {
        return when {
            lyricsSaved && coverSaved -> "已下载到 Music/GD音乐台，歌词和封面在同一文件夹"
            lyricsSaved && !hadCover -> "已下载，GD 音乐台没有给封面，歌词已保存在旁边"
            coverSaved && !hadLyrics -> "已下载，GD 音乐台没有给歌词，封面已保存在旁边"
            hadLyrics && hadCover -> "已下载，歌词和封面已写进歌曲文件"
            hadLyrics -> "已下载，歌词已写进歌曲，封面没从 GD 音乐台拿到"
            hadCover -> "已下载，封面已写进歌曲，歌词没从 GD 音乐台拿到"
            else -> "已下载歌曲，歌词和封面没从 GD 音乐台拿到"
        }
    }

    private suspend fun fetchCover(
        songId: Long,
        source: String,
        picId: String,
        artworkUri: String?,
        force: Boolean = false
    ): File? {
        val directory = File(context.cacheDir, "gdstudio").apply { mkdirs() }
        cacheCover(directory, songId, source, picId, force)?.let { return it }
        val remote = artworkUri?.takeIf { it.startsWith("http") } ?: return null
        val file = File(directory, "$songId.jpg")
        if (!force && isImageFile(file)) return file
        return runCatching {
            downloadImage(remote, file, force)
            file.takeIf(::isImageFile)
        }.getOrNull()
    }

    private suspend fun fillInfo(song: Song, track: Track): String {
        val title = track.name.trim().ifBlank { song.title }
        val artist = track.artists.joinToString(", ").trim().ifBlank { song.displayArtist }
        val album = track.album.trim().ifBlank { song.album }
        val songId = song.id.toLongOrNull() ?: return "这首歌还不能补信息"
        val cover = if (track.picId.isBlank()) {
            null
        } else {
            fetchCover(songId, track.source, track.picId, null, force = true)
        }
        val kept = cover?.let { keepCover(songId, it) ?: it }
        val audio = localAudioFile(song)
        val target = audio ?: writableAudio(song)
        val wrote = target?.let { writeTags(it, title, artist, album, null, kept, force = true) } == true
        val wroteCover = kept != null && (wrote || audio?.let { publishCover(it, kept) } == true)
        if (kept != null) musicDao.updateSongAlbumArt(songId, Uri.fromFile(kept).toString())
        contentUriOf(song)?.let { writeColumns(it, title, artist, album) }
        val artistChanged = artist != song.displayArtist
        val artistId = if (artistChanged) stableId("artist:$artist") else song.artistId
        val existingArtists = musicDao.getSongByIdOnce(songId)?.artistsJson
        if (artistChanged) {
            musicDao.updateSongMetadataAndArtistLinks(
                songId = songId,
                title = title,
                artist = artist,
                artistId = artistId,
                artistsJson = """[{"id":$artistId,"name":${jsonString(artist)},"primary":true}]""",
                album = album,
                genre = song.genre,
                trackNumber = song.trackNumber,
                discNumber = song.discNumber,
                artistsToEnsure = listOf(ArtistEntity(id = artistId, name = artist, trackCount = 1)),
                crossRefs = listOf(SongArtistCrossRef(songId = songId, artistId = artistId, isPrimary = true))
            )
        } else {
            musicDao.updateSongMetadata(
                songId = songId,
                title = title,
                artist = song.artist,
                artistId = song.artistId,
                artistsJson = existingArtists,
                album = album,
                genre = song.genre,
                trackNumber = song.trackNumber,
                discNumber = song.discNumber
            )
        }
        return when {
            wrote && wroteCover -> "已写入信息和封面"
            wrote -> "已写入信息，没有拿到封面"
            wroteCover -> "封面已写入，歌曲信息没有权限修改"
            else -> "没有权限修改这首歌的文件"
        }
    }

    private suspend fun fillCover(song: Song, track: Track): String {
        if (track.picId.isBlank()) return "未找到"
        val songId = song.id.toLongOrNull() ?: return "这首歌还不能补封面"
        val cover = fetchCover(songId, track.source, track.picId, null, force = true) ?: return "未找到"
        val kept = keepCover(songId, cover) ?: cover
        val audio = localAudioFile(song)
        val target = audio ?: writableAudio(song)
        val wroteFile = target?.let {
            runCatching { writeTags(it, song.title, song.artist, song.album, null, kept, force = true) }.getOrDefault(false)
        } == true
        val wroteSibling = audio?.let { publishCover(it, kept) } == true
        musicDao.updateSongAlbumArt(songId, Uri.fromFile(kept).toString())
        return when {
            wroteFile || wroteSibling -> "已下载封面并写入这首歌"
            else -> "封面已下载，这首歌的原文件没有权限修改"
        }
    }

    private suspend fun fillLyrics(song: Song, track: Track): String {
        if (track.lyricId.isBlank()) return "未找到"
        val text = lyricsWithRetry(track) ?: return "未找到"
        val songId = song.id.toLongOrNull() ?: return "这首歌还不能补歌词"
        val audio = localAudioFile(song)
        val target = audio ?: writableAudio(song)
        val wroteFile = target?.let {
            runCatching { writeTags(it, song.title, song.artist, song.album, text, null, force = true) }.getOrDefault(false)
        } == true
        val wroteSibling = audio?.let { publishLyrics(it, text) } == true
        lyricsDao.insert(LyricsEntity(songId = songId, content = text, isSynced = text.contains("["), source = "gdstudio"))
        musicDao.updateLyrics(songId, text)
        return when {
            wroteFile || wroteSibling -> "已下载歌词并写入这首歌"
            else -> "歌词已下载，这首歌的原文件没有权限修改"
        }
    }

    private suspend fun lyricsWithRetry(track: Track): String? {
        repeat(3) {
            val text = try {
                repository.lyrics(track.source, track.lyricId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun filled(current: String, incoming: String): String {
        val next = incoming.trim()
        if (next.isBlank() || blankMeta(next)) return current
        return if (blankMeta(current)) next else current
    }

    private fun alreadyHasCover(song: Song): Boolean {
        val art = song.albumArtUriString
        if (!art.isNullOrBlank() && !art.startsWith("http")) {
            val file = when {
                art.startsWith("file:") -> Uri.parse(art).path?.let(::File)
                art.startsWith("/") -> File(art)
                else -> null
            }
            if (file != null && isImageFile(file)) return true
        }
        val audio = localAudioFile(song) ?: return false
        if (siblingPresent(audio, ".jpg") || siblingPresent(audio, ".jpeg")) return true
        return embeddedPicture(audio)
    }

    private suspend fun alreadyHasLyrics(song: Song): Boolean {
        val songId = song.id.toLongOrNull() ?: return false
        val stored = lyricsDao.getLyrics(songId)?.content?.takeIf { it.isNotBlank() }
            ?: musicDao.getSongByIdOnce(songId)?.lyrics?.takeIf { it.isNotBlank() }
        if (!stored.isNullOrBlank()) return true
        val audio = localAudioFile(song) ?: return false
        return siblingPresent(audio, ".lrc")
    }

    private fun embeddedPicture(audio: File): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(audio.absolutePath)
            retriever.embeddedPicture != null
        } catch (_: Exception) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun localAudioFile(song: Song): File? {
        song.path.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.length() > 0L }?.let { return it }
        val uri = runCatching { Uri.parse(song.contentUriString) }.getOrNull() ?: return null
        if (uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        return null
    }

    private fun writableAudio(song: Song): Any? {
        return localAudioFile(song) ?: runCatching { Uri.parse(song.contentUriString) }.getOrNull()
            ?.takeIf { it.scheme == "content" }
    }

    private fun writeTags(
        target: Any,
        title: String,
        artist: String,
        album: String,
        lyrics: String?,
        cover: File?,
        force: Boolean = false
    ): Boolean {
        return when (target) {
            is File -> writeTags(target, title, artist, album, lyrics, cover, force)
            is Uri -> writeTags(target, title, artist, album, lyrics, cover, force)
            else -> false
        }
    }

    private fun contentUriOf(song: Song): Uri? {
        return runCatching { Uri.parse(song.contentUriString) }.getOrNull()
            ?.takeIf { it.scheme == "content" }
    }

    private fun openReadFd(song: Song): ParcelFileDescriptor? {
        localAudioFile(song)?.let { file ->
            return runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
        }
        val uri = contentUriOf(song) ?: return null
        return runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
    }

    private fun readTagMap(song: Song): Map<String, String> {
        val descriptor = openReadFd(song) ?: return emptyMap()
        return descriptor.use { fd ->
            val props = runCatching { TagLib.getMetadata(fd.dup().detachFd())?.propertyMap }.getOrNull()
            props?.mapValues { (_, value) -> value.firstOrNull().orEmpty() }.orEmpty()
        }
    }

    private fun coverOnFile(song: Song): Boolean {
        val audio = localAudioFile(song)
        if (audio != null && (siblingPresent(audio, ".jpg") || siblingPresent(audio, ".jpeg") || embeddedPicture(audio))) {
            return true
        }
        val uri = contentUriOf(song) ?: return false
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.embeddedPicture != null
        } catch (_: Exception) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun lyricsOnFile(song: Song): Boolean {
        val tags = readTagMap(song)
        if (!blankMeta(tags["LYRICS"])) return true
        val audio = localAudioFile(song)
        if (audio != null && siblingPresent(audio, ".lrc")) return true
        val songId = song.id.toLongOrNull() ?: return false
        val stored = lyricsDao.getLyrics(songId)?.content
        return !blankMeta(stored)
    }

    private fun siblingPresent(audio: File, extension: String): Boolean {
        val file = File(audio.parentFile, audio.nameWithoutExtension + extension)
        return if (extension == ".lrc") file.isFile && file.length() > 0L else isImageFile(file)
    }

    private fun publishCoverIfAbsent(audio: File, cover: File?): Boolean {
        if (siblingPresent(audio, ".jpg") || siblingPresent(audio, ".jpeg")) return false
        return publishCover(audio, cover)
    }

    private fun publishLyricsIfAbsent(audio: File, lyrics: String): Boolean {
        if (siblingPresent(audio, ".lrc")) return false
        return publishLyrics(audio, lyrics)
    }

    private suspend fun downloadImage(url: String, destination: File, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!force && isImageFile(destination)) return@withContext
        if (force && destination.exists()) destination.delete()
        destination.parentFile?.mkdirs()
        var last: Exception? = null
        repeat(3) { attempt ->
            val partial = File(destination.parentFile, destination.name + ".part")
            try {
                partial.delete()
                imageClient.newCall(imageRequest(url)).execute().use { response ->
                    if (!response.isSuccessful) throw GdStudioException("封面下载失败（${response.code}）")
                    val body = response.body ?: throw GdStudioException("封面下载失败")
                    partial.outputStream().use { output -> body.byteStream().copyTo(output) }
                }
                if (!isImageFile(partial)) throw GdStudioException("封面不是图片")
                if (isImageFile(destination)) {
                    partial.delete()
                    return@withContext
                }
                if (destination.exists()) destination.delete()
                if (!partial.renameTo(destination)) {
                    partial.copyTo(destination, overwrite = true)
                    partial.delete()
                }
                return@withContext
            } catch (error: CancellationException) {
                partial.delete()
                throw error
            } catch (error: Exception) {
                partial.delete()
                last = error
                if (attempt < 2) delay(600L * (attempt + 1))
            }
        }
        throw last ?: GdStudioException("封面下载失败")
    }

    private fun imageRequest(url: String): Request {
        val host = runCatching { url.toHttpUrl().host }.getOrNull().orEmpty()
        val referer = when {
            host.contains("126.net") || host.contains("163.com") -> "https://music.163.com/"
            host.contains("joox.com") -> "https://www.joox.com/"
            else -> "https://music.gdstudio.org/"
        }
        return Request.Builder()
            .url(url)
            .header("User-Agent", GdStudioApi.WEB_UA)
            .header("Referer", referer)
            .header("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
            .build()
    }

    private fun isImageFile(file: File): Boolean {
        if (!file.isFile || file.length() < 32L) return false
        val head = ByteArray(12)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        if (read < 3) return false
        if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return true
        if (head[0] == 0x89.toByte() && head[1] == 0x50.toByte()) return true
        if (head[0] == 0x47.toByte() && head[1] == 0x49.toByte()) return true
        return read >= 4 && head.decodeToString(0, 4) == "RIFF"
    }

    private fun publishLyrics(audio: File, lyrics: String?): Boolean {
        if (lyrics.isNullOrBlank()) return false
        val name = audio.nameWithoutExtension + ".lrc"
        val saved = writeSibling(audio.parentFile, name, lyrics.toByteArray(Charsets.UTF_8)) ||
            insertBeside(
                audio.parentFile,
                name,
                "text/plain",
                lyrics.toByteArray(Charsets.UTF_8),
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            )
        if (saved) SidecarMedia.invalidate(audio.absolutePath)
        return saved
    }

    private fun publishCover(audio: File, cover: File?): Boolean {
        val jpeg = cover?.let { jpegBytes(it) } ?: return false
        val name = audio.nameWithoutExtension + ".jpg"
        val relative = relativeFolderOf(audio.parentFile)
        val allowImagesCollection = relative != null && (
            relative.startsWith("Pictures/", ignoreCase = true) ||
                relative.startsWith("DCIM/", ignoreCase = true)
            )
        val saved = writeSibling(audio.parentFile, name, jpeg) ||
            (allowImagesCollection && insertBeside(
                audio.parentFile,
                name,
                "image/jpeg",
                jpeg,
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            )) ||
            insertBeside(
                audio.parentFile,
                name,
                "image/jpeg",
                jpeg,
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            )
        if (saved) SidecarMedia.invalidate(audio.absolutePath)
        return saved
    }

    private fun writeSibling(parent: File?, name: String, bytes: ByteArray): Boolean {
        if (parent == null || bytes.isEmpty()) return false
        return runCatching {
            val file = File(parent, name)
            file.writeBytes(bytes)
            file.isFile && file.length() > 0L
        }.getOrDefault(false)
    }

    private fun relativeFolderOf(parent: File?): String? {
        val normalized = parent?.absolutePath?.replace('\\', '/')?.trimEnd('/') ?: return null
        val roots = listOf("/storage/emulated/0/", "/storage/self/primary/", "/sdcard/")
        val root = roots.firstOrNull { normalized.startsWith(it) } ?: return null
        val rest = normalized.removePrefix(root).trim('/')
        if (rest.isBlank()) return null
        return "$rest/"
    }

    private fun insertBeside(parent: File?, name: String, mime: String, bytes: ByteArray, collection: Uri): Boolean {
        val relative = relativeFolderOf(parent) ?: "$MUSIC_FOLDER/"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return false
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { output -> output.write(bytes) } != null
        }.getOrDefault(false)
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        runCatching { resolver.update(uri, done, null, null) }
        return true
    }

    private fun canRead(uri: Uri): Boolean {
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize > 0L } ?: false
        }.getOrDefault(false)
    }

    private fun needsEmbeddedTags(uri: Uri, lyrics: String?): Boolean {
        val retriever = MediaMetadataRetriever()
        val missingCore = try {
            retriever.setDataSource(context, uri)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val picture = retriever.embeddedPicture
            blankMeta(artist) || blankMeta(title) || picture == null
        } catch (_: Exception) {
            true
        } finally {
            runCatching { retriever.release() }
        }
        return missingCore || !lyrics.isNullOrBlank()
    }

    private fun writeColumns(uri: Uri, title: String, artist: String, album: String) {
        val values = ContentValues().apply {
            if (title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, title)
            if (artist.isNotBlank()) {
                put(MediaStore.Audio.Media.ARTIST, artist)
                put(MediaStore.Audio.Media.ALBUM_ARTIST, artist)
            }
            if (album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, album)
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 0)
        }
        runCatching { context.contentResolver.update(uri, values, null, null) }
    }

    private fun writeTags(
        target: Uri,
        title: String,
        artist: String,
        album: String,
        lyrics: String?,
        cover: File?,
        force: Boolean = false
    ): Boolean {
        val descriptor = runCatching { context.contentResolver.openFileDescriptor(target, "rw") }.getOrNull() ?: return false
        return writeTags(descriptor, title, artist, album, lyrics, cover, force)
    }

    private fun writeTags(
        target: File,
        title: String,
        artist: String,
        album: String,
        lyrics: String?,
        cover: File?,
        force: Boolean = false
    ): Boolean {
        val descriptor = runCatching {
            ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_WRITE)
        }.getOrNull() ?: return false
        return writeTags(descriptor, title, artist, album, lyrics, cover, force)
    }

    private fun writeTags(
        descriptor: ParcelFileDescriptor,
        title: String,
        artist: String,
        album: String,
        lyrics: String?,
        cover: File?,
        force: Boolean
    ): Boolean {
        return descriptor.use { fd ->
            val existing = runCatching { TagLib.getMetadata(fd.dup().detachFd())?.propertyMap }.getOrNull()
            val map = HashMap<String, Array<String>>()
            existing?.forEach { (key, value) -> map[key] = value }
            fun fill(key: String, value: String) {
                val current = map[key]?.firstOrNull().orEmpty()
                if (!blankMeta(value) && (force || blankMeta(current))) map[key] = arrayOf(value)
            }
            fill("TITLE", title)
            fill("ARTIST", artist)
            fill("ALBUMARTIST", artist)
            fill("ALBUM", album)
            fill("LYRICS", lyrics.orEmpty())
            val saved = runCatching { TagLib.savePropertyMap(fd.dup().detachFd(), map) }.getOrDefault(false)
            val jpeg = cover?.let { jpegBytes(it) } ?: return@use saved
            val pictured = runCatching {
                TagLib.savePictures(
                    fd.dup().detachFd(),
                    arrayOf(
                        Picture(
                            data = jpeg,
                            description = "Front Cover",
                            pictureType = "Front Cover",
                            mimeType = "image/jpeg"
                        )
                    )
                )
            }.getOrDefault(false)
            saved || pictured
        }
    }

    private fun jpegBytes(cover: File): ByteArray? {
        val raw = runCatching { cover.readBytes() }.getOrNull() ?: return null
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()) return raw
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        val output = ByteArrayOutputStream()
        val saved = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
        bitmap.recycle()
        return if (saved) output.toByteArray() else null
    }

    private fun keepCover(songId: Long, cover: File?): File? {
        if (cover == null || !cover.isFile || cover.length() == 0L) return null
        val destination = File(File(context.filesDir, "gdstudio-covers").apply { mkdirs() }, "$songId.jpg")
        if (cover.absolutePath == destination.absolutePath) return destination
        return runCatching {
            cover.copyTo(destination, overwrite = true)
            destination
        }.getOrNull()
    }

    private fun blankMeta(value: String?): Boolean {
        val text = value.orEmpty().trim().lowercase()
        return text.isEmpty() || text == "<unknown>" || text == "unknown" ||
            text == "unknown artist" || text == "unknown album" || text == "unknown title" ||
            text == "未知" || text == "未知歌手" || text == "未知专辑" || text == "未知歌曲"
    }

    private suspend fun saveSong(
        song: Song,
        audio: File?,
        cover: File?,
        lyrics: String?,
        duration: Long,
        contentUri: String,
        parent: String,
        sourceType: Int
    ): Song {
        val songId = song.id.toLong()
        val existing = musicDao.getSongByIdOnce(songId)
        val title = song.title.ifBlank { existing?.title.orEmpty() }
        val artistName = song.artist.ifBlank { existing?.artistName.orEmpty() }.ifBlank { "未知歌手" }
        val albumName = song.album.ifBlank { existing?.albumName.orEmpty() }.ifBlank { "未知专辑" }
        val artistId = song.artistId.takeIf { it > 0L } ?: existing?.artistId?.takeIf { it > 0L } ?: stableId("artist:$artistName")
        val albumId = song.albumId.takeIf { it > 0L } ?: existing?.albumId?.takeIf { it > 0L } ?: stableId("album:$artistName:$albumName")
        val now = System.currentTimeMillis()
        musicDao.insertArtists(
            listOf(ArtistEntity(id = artistId, name = artistName, trackCount = 1))
        )
        musicDao.insertAlbums(
            listOf(
                AlbumEntity(
                    id = albumId,
                    title = albumName,
                    artistName = artistName,
                    artistId = artistId,
                    albumArtUriString = cover?.let { Uri.fromFile(it).toString() } ?: existing?.albumArtUriString,
                    songCount = 1,
                    dateAdded = existing?.dateAdded ?: now,
                    year = existing?.year ?: 0
                )
            )
        )
        val entity = SongEntity(
            id = songId,
            title = title,
            artistName = artistName,
            artistId = artistId,
            albumArtist = artistName,
            albumName = albumName,
            albumId = albumId,
            contentUriString = contentUri,
            albumArtUriString = cover?.let { Uri.fromFile(it).toString() } ?: song.albumArtUriString ?: existing?.albumArtUriString,
            duration = duration.takeIf { it > 0L } ?: existing?.duration ?: 0L,
            genre = existing?.genre,
            filePath = audio?.absolutePath.orEmpty(),
            parentDirectoryPath = parent,
            isFavorite = existing?.isFavorite ?: false,
            lyrics = lyrics ?: existing?.lyrics,
            dateAdded = existing?.dateAdded ?: now,
            mimeType = audio?.let(::mimeOf) ?: existing?.mimeType,
            sourceType = sourceType,
            artistsJson = """[{"id":$artistId,"name":${jsonString(artistName)},"primary":true}]"""
        )
        musicDao.insertSongs(listOf(entity))
        musicDao.insertSongArtistCrossRefs(
            listOf(SongArtistCrossRef(songId = songId, artistId = artistId, isPrimary = true))
        )
        return entity.toSong()
    }

    private suspend fun cacheCover(
        directory: File,
        songId: Long,
        source: String,
        picId: String,
        force: Boolean = false
    ): File? {
        if (picId.isBlank()) return null
        val file = File(directory, "$songId.jpg")
        if (!force && isImageFile(file)) return file
        if (file.exists()) file.delete()
        repeat(3) {
            val coverUrl = runCatching { repository.coverUrl(source, picId) }.getOrNull()
            if (!coverUrl.isNullOrBlank()) {
                val saved = runCatching { downloadImage(coverUrl, file, force) }.isSuccess && isImageFile(file)
                if (saved) return file
                if (file.exists() && !isImageFile(file)) file.delete()
            }
        }
        return null
    }

    private fun prunePlayCache(directory: File, keep: File) {
        val files = directory.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }?.toMutableList() ?: return
        var total = files.sumOf { it.length() }
        val limit = 400L * 1024 * 1024
        val freshUntil = System.currentTimeMillis() - 3 * 60 * 60 * 1000L
        while (files.size > 8 && (files.size > 30 || total > limit)) {
            val oldest = files.removeAt(0)
            if (oldest.absolutePath == keep.absolutePath) continue
            if (oldest.lastModified() > freshUntil) continue
            total -= oldest.length()
            oldest.delete()
        }
    }

    private fun findCachedAudio(songId: Long, br: String): File? {
        val directory = File(context.cacheDir, "gdstudio")
        val files = directory.listFiles()?.filter { file ->
            file.isFile &&
                file.length() > 0L &&
                !file.name.endsWith(".part") &&
                file.extension.lowercase() !in setOf("jpg", "jpeg", "lrc", "txt", "part")
        }.orEmpty()
        files.firstOrNull { it.name.startsWith("$songId-$br.") }?.let { return it }
        return files.firstOrNull { it.name.startsWith("$songId.") && sameCachedQuality(it, br) }
    }

    private fun sameCachedQuality(file: File, br: String): Boolean {
        if (file.name.contains("-$br.")) return true
        val kbps = metadata(file, MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.div(1000)
        val bits = metadata(file, MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull()
        return when (br) {
            "128" -> kbps != null && kbps in 96..160
            "192" -> kbps != null && kbps in 161..250
            "320" -> kbps != null && kbps in 251..450
            "740" -> bits == 16 || (file.extension.equals("flac", true) && bits == null && (kbps ?: 0) > 450)
            "999" -> bits != null && bits >= 24
            else -> false
        }
    }

    private fun metadata(file: File, key: Int): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(key)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun storedPlayable(songId: Long): Song? {
        val existing = musicDao.getSongByIdOnce(songId) ?: return null
        val file = existing.filePath.takeIf { it.isNotBlank() }?.let(::File)
        if (file != null && playableAudio(file)) {
            if (isCacheFile(file.absolutePath)) file.setLastModified(System.currentTimeMillis())
            return existing.toSong()
        }
        val uri = runCatching { Uri.parse(existing.contentUriString) }.getOrNull()
        if (uri?.scheme == "content" && canRead(uri)) return existing.toSong()
        return null
    }

    private fun playableAudio(file: File): Boolean {
        if (!file.isFile || file.length() < 16 * 1024) return false
        if (readDuration(file) > 0L) return true
        val head = runCatching {
            file.inputStream().use { input -> ByteArray(12).also { input.read(it) } }
        }.getOrNull() ?: return false
        val text = head.decodeToString().trimStart()
        return !text.startsWith("<") && !text.startsWith("{")
    }

    private fun isPublicMusic(path: String): Boolean {
        return path.contains("${File.separator}Music${File.separator}GD音乐台${File.separator}")
    }

    private fun isLibraryFile(path: String): Boolean {
        return isPublicMusic(path) ||
            path.contains("${File.separator}files${File.separator}gdstudio${File.separator}")
    }

    private fun isCacheFile(path: String): Boolean {
        return path.contains("${File.separator}cache${File.separator}") && path.contains("${File.separator}gdstudio${File.separator}")
    }

    private fun cachedAtQuality(path: String, songId: Long, br: String): Boolean {
        return File(path).name.startsWith("$songId-$br")
    }

    private fun remoteSong(track: Track, songId: Long, quality: String): Song {
        val artistName = track.artists.joinToString(", ").ifBlank { "未知歌手" }
        val albumName = track.album.ifBlank { "未知专辑" }
        val artistId = stableId("artist:$artistName")
        val albumId = stableId("album:$artistName:$albumName")
        return Song(
            id = songId.toString(),
            title = track.name,
            artist = artistName,
            artistId = artistId,
            artists = listOf(ArtistRef(id = artistId, name = artistName, isPrimary = true)),
            album = albumName,
            albumId = albumId,
            path = "",
            contentUriString = GdStudioApi.trackUri(track.source, track.id, track.lyricId, quality) +
                "&pic=${Uri.encode(track.picId)}",
            albumArtUriString = null,
            duration = 0L,
            mimeType = null,
            bitrate = null,
            sampleRate = null
        )
    }

    private fun picIdOf(song: Song): String {
        return Uri.parse(song.contentUriString).getQueryParameter("pic").orEmpty()
    }

    private fun download(url: String, destination: File) {
        if (destination.isFile && destination.length() > 0L) return
        val partial = File(destination.parentFile, destination.name + ".part")
        partial.delete()
        val request = Request.Builder().url(url).build()
        try {
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw GdStudioException("下载失败（${response.code}）")
                val body = response.body ?: throw GdStudioException("下载失败")
                partial.outputStream().use { output -> body.byteStream().copyTo(output) }
            }
        } catch (error: Exception) {
            partial.delete()
            throw error
        }
        if (partial.length() == 0L || !playableAudio(partial)) {
            partial.delete()
            throw GdStudioException("下载到的文件是空的")
        }
        if (destination.exists()) destination.delete()
        if (!partial.renameTo(destination)) {
            partial.copyTo(destination, overwrite = true)
            partial.delete()
        }
    }

    private fun readDuration(file: File): Long = readDuration { retriever ->
        retriever.setDataSource(file.absolutePath)
    }

    private fun readDuration(uri: Uri): Long = readDuration { retriever ->
        retriever.setDataSource(context, uri)
    }

    private fun readDuration(open: (MediaMetadataRetriever) -> Unit): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            open(retriever)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extensionOf(url: String, br: String): String {
        val path = url.substringBefore('?').substringAfterLast('/')
        val ext = path.substringAfterLast('.', "")
        if (ext.length in 2..4) return ".$ext"
        return if (br == "740" || br == "999") ".flac" else ".mp3"
    }

    private fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "flac" -> "audio/flac"
        "m4a", "mp4" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        else -> "audio/mpeg"
    }

    private fun jsonString(value: String): String {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    companion object {
        private const val CLOUD_PARENT = "/Cloud/GD"
        private const val MUSIC_FOLDER = "Music/GD音乐台"

        fun stableId(key: String): Long {
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            var value = 0L
            for (index in 0 until 7) {
                value = (value shl 8) or (digest[index].toLong() and 0xff)
            }
            return value and Long.MAX_VALUE
        }
    }
}
