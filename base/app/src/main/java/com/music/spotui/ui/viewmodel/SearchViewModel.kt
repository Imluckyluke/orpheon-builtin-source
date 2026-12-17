package com.music.spotui.ui.viewmodel

import com.music.spotui.di.Graph
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SearchResults
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.ui.repository.AppRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SearchViewModel constructor(private val repository: AppRepository = Graph.repository, private val currentSongState: CurrentSongState = Graph.currentSongState) : ViewModel() {

    private val _songs : MutableStateFlow<Response<List<SongsModel>>> = MutableStateFlow(Response.Loading())
    val songs : StateFlow<Response<List<SongsModel>>> = _songs

    private val _results : MutableStateFlow<Response<SearchResults>> = MutableStateFlow(Response.Success(SearchResults()))
    val results : StateFlow<Response<SearchResults>> = _results

    val likeState = currentSongState.likeState

    val currentSongId: State<Int> get() = currentSongState.songId


    fun updateLikeState(likeState : Boolean){
        currentSongState.updateLikeState(likeState)
    }

    private var searchJob: Job? = null

    /** What is typed and the chip picked: kept here so they are still there back from a result. */
    var query by androidx.compose.runtime.mutableStateOf("")
    var filter by androidx.compose.runtime.mutableStateOf(com.music.spotui.ui.screens.SearchFilter.Top)

    /** Runs the last search again (after an error). */
    fun retry() = search(query)

    init {
        // Start empty — results come from live searches, not the rate-limited
        // personalized top-tracks feed (which returned 429 and blanked the screen).
        _songs.value = Response.Success(emptyList())
    }

    fun updateQueue(songs: List<SongsModel>) = currentSongState.updateQueue(songs)

    /**
     * Start playback of a single search result as a *radio*, the way Spotify does:
     * the queue becomes just this track, then Spotify-recommended tracks (seeded from
     * it) are appended as they load — instead of queuing the rest of the search list
     * (which made playback "just go down the search results"). The append is skipped
     * if the user has since started something else.
     */
    fun startRadioFromSong(song: SongsModel) {
        currentSongState.updateQueue(listOf(song))
        val seed = song.spotifyTrackId
        // A song from the built-in source's own search (yt_<videoId>) or a catalog provider
        // ("deezer.<id>") has no Spotify id: the local taste seeds the radio instead.
        if (seed.isBlank() || seed.startsWith("yt_") || seed.contains('.')) {
            if (seed.isNotBlank()) viewModelScope.launch(Dispatchers.IO) {
                val recs = runCatching { com.music.spotui.data.api.LocalTaste.radio(song.title, song.singer, seed) }.getOrDefault(emptyList())
                val current = currentSongState.queue.value
                if (current.size == 1 && current.first().id == song.id && recs.isNotEmpty()) {
                    currentSongState.updateQueue(current + recs)
                }
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val recs = repository.provideRecommendations(listOf(seed))
            val current = currentSongState.queue.value
            // Only extend if this radio is still the active queue (user didn't tap away).
            if (current.size == 1 && current.first().id == song.id) {
                val fresh = recs.filter { it.id != song.id }
                if (fresh.isNotEmpty()) currentSongState.updateQueue(current + fresh)
            }
        }
    }

    fun updateSongState(coverUri: String, title: String, singer: String, playingState: Boolean, songId : Int, songIndex : Int = 0, album : String = "") {
        currentSongState.updateSongState(coverUri, title, singer, playingState, songId, songIndex, album)
    }

    fun search(query: String) {
        this.query = query
        searchJob?.cancel()
        // Typed again lately (back to a shorter text, a retyped word): the results of then, at once.
        RecentSearches.get(query)?.let { cached ->
            _results.value = Response.Success(cached)
            _songs.value = Response.Success(cached.songs)
            return
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            delay(300) // the debounce: a result per pause in typing, not per letter
            var meta: SearchResults? = null
            var metaError: String? = null
            var ytSongs: List<SongsModel>? = null
            var ytPlaylists: List<com.music.spotui.data.entity.LibraryEntry>? = null
            var lastPublished: SearchResults? = null
            // What the screen sees: the stream source's own results (playable) before the
            // metadata provider's, merged as each side answers.
            fun publish() {
                val base = meta
                val yt = ytSongs.orEmpty()
                val merged = when {
                    // Originals first: the metadata catalog's rows (Deezer, YouTube Music's own
                    // art tracks…), which carry the clean title/artist and find lyrics; the
                    // stream source's own YouTube results fill in after them, the same
                    // recording only once.
                    base != null -> base.copy(
                        songs = mergeSongs(base.songs, yt),
                        playlists = mergePlaylists(base.playlists, ytPlaylists.orEmpty()),
                    )
                    yt.isNotEmpty() -> SearchResults(songs = yt)
                    else -> null
                } ?: return
                if (merged == lastPublished) return
                lastPublished = merged
                _results.value = Response.Success(merged)
                _songs.value = Response.Success(merged.songs)
            }
            coroutineScope {
                // Our own stream source (YouTube) searched alongside the metadata provider.
                launch(Dispatchers.IO) {
                    ytSongs = try {
                        com.music.spotui.nativeaudio.BuiltinAudio.searchSongs(query, 20)
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        emptyList()
                    }
                    if (meta != null || metaError != null || ytSongs.orEmpty().isNotEmpty() || ytPlaylists.orEmpty().isNotEmpty()) publish()
                }
                launch(Dispatchers.IO) {
                    ytPlaylists = try {
                        com.music.spotui.data.api.PlaylistSearch.search(query, 15)
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        emptyList()
                    }
                    if (meta != null || metaError != null || ytPlaylists.orEmpty().isNotEmpty()) publish()
                }
                launch(Dispatchers.IO) {
                    repository.searchEverything(query).collect { result ->
                        when (result) {
                            is Response.Success -> { meta = result.data; metaError = null; publish() }
                            is Response.Error -> {
                                metaError = result.error
                                if (ytSongs == null) {
                                    _results.value = result
                                    _songs.value = Response.Error(result.error)
                                } else publish()
                            }
                            is Response.Loading -> if (meta == null && ytSongs == null) {
                                _results.value = Response.Loading()
                                _songs.value = Response.Loading()
                            }
                        }
                    }
                }
            }
            // Only a search that ran to its end (not one cut by the next letter, nor an error) is remembered.
            lastPublished?.let { RecentSearches.put(query, it) }
        }
    }

    private fun fold(x: String): String = java.text.Normalizer
        .normalize(x.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{M}+"""), "")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
        .trim()

    private fun songKey(s: SongsModel): String = fold(s.title) + "|" + fold(s.singer.substringBefore(',').trim())

    /**
     * The stream source's own results ([extra], which always have a playable source) first, then
     * the metadata catalog's rows that no stream source result already covers. A catalog row only
     * says the recording exists; it may end in a preview, so the playable one leads.
     */
    private fun mergeSongs(originals: List<SongsModel>, extra: List<SongsModel>): List<SongsModel> {
        val out = ArrayList<SongsModel>(originals.size + extra.size)
        val seen = HashSet<String>()
        var added = 0
        for (s in extra) {
            if (added >= EXTRA_SONGS) break
            val k = songKey(s)
            if (k == "|" || seen.add(k)) { out += s; added++ }
        }
        for (s in originals) {
            val k = songKey(s)
            if (k == "|" || seen.add(k)) out += s
        }
        return out
    }

    private fun mergePlaylists(catalog: List<com.music.spotui.data.entity.LibraryEntry>, extra: List<com.music.spotui.data.entity.LibraryEntry>): List<com.music.spotui.data.entity.LibraryEntry> {
        val out = ArrayList<com.music.spotui.data.entity.LibraryEntry>()
        val seen = HashSet<String>()
        for (p in catalog + extra) {
            val key = p.spotifyId.ifBlank { p.uri.ifBlank { p.name } }
            if (seen.add(key)) out += p
        }
        return out
    }

    private companion object {
        /** How many of the stream source's own results are shown after the catalog's. */
        const val EXTRA_SONGS = 10
    }

    /** The last searches by their text, for a few minutes; shared by every instance. */
    private object RecentSearches {
        private const val KEEP = 20
        private const val FRESH_MS = 3 * 60_000L
        private val map = object : LinkedHashMap<String, Pair<Long, SearchResults>>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, SearchResults>>) = size > KEEP
        }

        @Synchronized fun get(query: String): SearchResults? =
            map[key(query)]?.takeIf { System.currentTimeMillis() - it.first < FRESH_MS }?.second

        @Synchronized fun put(query: String, results: SearchResults) {
            if (results != SearchResults()) map[key(query)] = System.currentTimeMillis() to results
        }

        private fun key(query: String) = query.trim().lowercase()
    }
}
