package com.theveloper.pixelplay.presentation.viewmodel

import com.theveloper.pixelplay.data.gdstudio.GdStudioLibrary
import com.theveloper.pixelplay.data.model.SearchFilterType
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.model.SearchHistoryItem
import com.theveloper.pixelplay.data.model.SearchResultItem
import com.theveloper.pixelplay.data.repository.MusicRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.FlowPreview

enum class SearchStatus {
    Idle,
    Searching,
    Failed,
    Ready
}

/**
 * Manages search state and operations.
 * Extracted from PlayerViewModel to improve modularity.
 *
 * Responsibilities:
 * - Search query execution
 * - Search filter management
 * - Search history CRUD operations
 */
@Singleton
class SearchStateHolder @Inject constructor(
    private val musicRepository: MusicRepository,
    private val gdStudioLibrary: GdStudioLibrary
) {
    private companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
    }

    private data class SearchRequest(
        val query: String,
        val requestId: Long,
        val fetchOnline: Boolean
    )

    // Search State
    private val _searchResults = MutableStateFlow<ImmutableList<SearchResultItem>>(persistentListOf())
    val searchResults = _searchResults.asStateFlow()

    private val _searchStatus = MutableStateFlow(SearchStatus.Idle)
    val searchStatus = _searchStatus.asStateFlow()
    private val _onlineFailure = MutableStateFlow<String?>(null)
    val onlineFailure = _onlineFailure.asStateFlow()

    private val _selectedSearchFilter = MutableStateFlow(SearchFilterType.ALL)
    val selectedSearchFilter = _selectedSearchFilter.asStateFlow()

    private val _searchHistory = MutableStateFlow<ImmutableList<SearchHistoryItem>>(persistentListOf())
    val searchHistory = _searchHistory.asStateFlow()

    private val searchRequests = MutableSharedFlow<SearchRequest>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val latestSearchRequestId = AtomicLong(0L)
    @Volatile private var protectedOnlineQuery = ""
    @Volatile private var protectedOnlineUntil = 0L
    private var rememberedOnlineSongs: List<Song> = emptyList()
    private var rememberedOnlineQuery: String = ""

    private var scope: CoroutineScope? = null
    private var searchJob: Job? = null

    /**
     * Initialize with ViewModel scope.
     */
    fun initialize(scope: CoroutineScope) {
        this.scope = scope
        observeSearchRequests()
    }

    @OptIn(FlowPreview::class)
    private fun observeSearchRequests() {
        searchJob?.cancel()
        searchJob = scope?.launch {
            searchRequests
                .debounce { request -> if (request.fetchOnline) 0L else SEARCH_DEBOUNCE_MS }
                .collectLatest { request ->
                    val normalizedQuery = request.query

                    if (normalizedQuery.isBlank()) {
                        rememberedOnlineSongs = emptyList()
                        rememberedOnlineQuery = ""
                        if (_searchResults.value.isNotEmpty()) {
                            _searchResults.value = persistentListOf()
                        }
                        _searchStatus.value = SearchStatus.Idle
                        return@collectLatest
                    }
                    if (normalizedQuery != rememberedOnlineQuery) {
                        rememberedOnlineSongs = emptyList()
                        rememberedOnlineQuery = ""
                    }

                    try {
                        val currentFilter = _selectedSearchFilter.value
                        coroutineScope {
                            val shownLocal = java.util.concurrent.atomic.AtomicReference<List<SearchResultItem>>(emptyList())
                            val localDeferred = async {
                                withContext(Dispatchers.IO) {
                                    musicRepository.searchAll(normalizedQuery, currentFilter).first()
                                }.sortedWith(
                                    compareBy { result ->
                                        when (result) {
                                            is SearchResultItem.SongItem -> 0
                                            is SearchResultItem.AlbumItem -> 1
                                            is SearchResultItem.ArtistItem -> 2
                                            is SearchResultItem.PlaylistItem -> 3
                                        }
                                    }
                                )
                            }
                            val fetchesOnline = request.fetchOnline &&
                                (currentFilter == SearchFilterType.ALL || currentFilter == SearchFilterType.SONGS)
                            val onlineDeferred = if (fetchesOnline) {
                                async {
                                    val first = withTimeout(8_000) { gdStudioLibrary.search(normalizedQuery) }
                                    if (request.requestId == latestSearchRequestId.get()) {
                                        rememberedOnlineSongs = first
                                        rememberedOnlineQuery = normalizedQuery
                                        _searchResults.value = mergeOnlineSongs(shownLocal.get(), first)
                                        _onlineFailure.value = null
                                        _searchStatus.value = SearchStatus.Ready
                                    }
                                    val more = try {
                                        gdStudioLibrary.searchOtherSources(normalizedQuery)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                    val listed = (first + more).distinctBy { it.id }
                                    if (request.requestId == latestSearchRequestId.get() && more.isNotEmpty()) {
                                        rememberedOnlineSongs = listed
                                        _searchResults.value = mergeOnlineSongs(shownLocal.get(), listed)
                                    }
                                    val covered = try {
                                        gdStudioLibrary.withCovers(listed)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        listed
                                    }
                                    covered
                                }
                            } else {
                                null
                            }
                            val local = try {
                                withTimeout(8_000) { localDeferred.await() }
                            } catch (_: TimeoutCancellationException) {
                                localDeferred.cancel()
                                emptyList()
                            }
                            shownLocal.set(local)
                            if (request.requestId != latestSearchRequestId.get()) return@coroutineScope
                            _searchResults.value = mergeOnlineSongs(local, keptOnlineSongs(normalizedQuery, currentFilter))
                            if (onlineDeferred == null) {
                                _searchStatus.value = SearchStatus.Ready
                                return@coroutineScope
                            }
                            val online = try {
                                onlineDeferred.await()
                            } catch (error: TimeoutCancellationException) {
                                if (request.requestId == latestSearchRequestId.get()) {
                                    Timber.e(error, "Online search timed out for query: $normalizedQuery")
                                    markOnlineFailed("在线搜索超时")
                                }
                                return@coroutineScope
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                if (request.requestId == latestSearchRequestId.get()) {
                                    Timber.e(error, "Online search failed for query: $normalizedQuery")
                                    markOnlineFailed(error.message)
                                }
                                return@coroutineScope
                            }
                            if (request.requestId != latestSearchRequestId.get()) return@coroutineScope
                            rememberedOnlineSongs = online
                            rememberedOnlineQuery = normalizedQuery
                            _searchResults.value = mergeOnlineSongs(local, online)
                            _onlineFailure.value = null
                            _searchStatus.value = SearchStatus.Ready
                        }
                    } catch (_: CancellationException) {
                        // Superseded by a newer query; ignore.
                    } catch (e: Exception) {
                        if (request.requestId == latestSearchRequestId.get()) {
                            Timber.e(e, "Error performing search for query: $normalizedQuery")
                            markOnlineFailed(e.message)
                        }
                    }
                }
        }
    }

    private fun markOnlineFailed(reason: String?) {
        val text = reason?.trim()?.takeIf { it.isNotEmpty() } ?: "在线搜索失败"
        _onlineFailure.value = text
        _searchStatus.value = SearchStatus.Failed
    }

    private fun keptOnlineSongs(query: String, filter: SearchFilterType): List<Song> {
        if (query != rememberedOnlineQuery) return emptyList()
        if (filter != SearchFilterType.ALL && filter != SearchFilterType.SONGS) return emptyList()
        return rememberedOnlineSongs
    }

    private fun mergeOnlineSongs(
        local: List<SearchResultItem>,
        online: List<Song>
    ): ImmutableList<SearchResultItem> {
        if (online.isEmpty()) return local.toImmutableList()
        val seen = local.mapNotNull { item ->
            (item as? SearchResultItem.SongItem)?.song?.id
        }.toSet()
        return (local + online.filter { it.id !in seen }.map { SearchResultItem.SongItem(it) }).toImmutableList()
    }

    fun updateSearchFilter(filterType: SearchFilterType) {
        _selectedSearchFilter.value = filterType
    }

    fun loadSearchHistory(limit: Int = 15) {
        scope?.launch {
            try {
                val history = withContext(Dispatchers.IO) {
                    musicRepository.getRecentSearchHistory(limit)
                }
                _searchHistory.value = history.toImmutableList()
            } catch (e: Exception) {
                Timber.e(e, "Error loading search history")
            }
        }
    }

    fun onSearchQuerySubmitted(query: String) {
        scope?.launch {
            if (query.isNotBlank()) {
                try {
                    withContext(Dispatchers.IO) {
                        musicRepository.addSearchHistoryItem(query)
                    }
                    loadSearchHistory()
                } catch (e: Exception) {
                    Timber.e(e, "Error adding search history item")
                }
            }
        }
    }

    fun performSearch(query: String, fetchOnline: Boolean = false) {
        val normalizedQuery = query.trim()
        val now = System.currentTimeMillis()
        if (!fetchOnline &&
            normalizedQuery == protectedOnlineQuery &&
            now < protectedOnlineUntil
        ) {
            return
        }
        if (fetchOnline && normalizedQuery.isNotBlank()) {
            protectedOnlineQuery = normalizedQuery
            protectedOnlineUntil = now + 1_500L
        }

        val requestId = latestSearchRequestId.incrementAndGet()

        if (normalizedQuery.isBlank()) {
            if (_searchResults.value.isNotEmpty()) {
                _searchResults.value = persistentListOf()
            }
            _searchStatus.value = SearchStatus.Idle
        } else if (fetchOnline) {
            _onlineFailure.value = null
            _searchStatus.value = SearchStatus.Searching
        }

        searchRequests.tryEmit(SearchRequest(normalizedQuery, requestId, fetchOnline && normalizedQuery.isNotBlank()))
    }

    fun deleteSearchHistoryItem(query: String) {
        scope?.launch {
            try {
                withContext(Dispatchers.IO) {
                    musicRepository.deleteSearchHistoryItemByQuery(query)
                }
                loadSearchHistory()
            } catch (e: Exception) {
                Timber.e(e, "Error deleting search history item")
            }
        }
    }

    fun clearSearchHistory() {
        scope?.launch {
            try {
                withContext(Dispatchers.IO) {
                    musicRepository.clearSearchHistory()
                }
                _searchHistory.value = persistentListOf()
            } catch (e: Exception) {
                Timber.e(e, "Error clearing search history")
            }
        }
    }

    fun onCleared() {
        searchJob?.cancel()
        scope = null
    }
}
