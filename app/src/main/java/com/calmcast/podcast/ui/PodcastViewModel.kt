package com.calmcast.podcast.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.calmcast.podcast.CalmCastApplication
import com.calmcast.podcast.PlaybackService
import com.calmcast.podcast.PlaybackError
import com.calmcast.podcast.api.FeedGoneException
import com.calmcast.podcast.api.FeedNotFoundException
import com.calmcast.podcast.data.EpisodeArchiveManager
import com.calmcast.podcast.data.EpisodeSortOrder
import com.calmcast.podcast.data.NowPlayingStorage
import com.calmcast.podcast.data.PodcastSnapshot
import com.calmcast.podcast.data.PlaybackPosition
import com.calmcast.podcast.data.PlaybackPositionDao
import com.calmcast.podcast.data.Podcast
import com.calmcast.podcast.data.PodcastDao
import com.calmcast.podcast.data.PodcastRepository
import com.calmcast.podcast.data.PodcastRepository.Episode
import com.calmcast.podcast.data.PodcastRepository.PodcastWithEpisodes
import com.calmcast.podcast.data.SettingsManager
import com.calmcast.podcast.data.SubscriptionManager
import com.calmcast.podcast.data.DownloadLocation
import com.calmcast.podcast.data.download.Download
import com.calmcast.podcast.data.download.DownloadDao
import com.calmcast.podcast.data.download.DownloadManager
import com.calmcast.podcast.data.download.StorageManager
import com.calmcast.podcast.utils.DateTimeFormatter
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.io.File
import java.util.concurrent.TimeUnit

class PodcastViewModel(
    private val application: Application,
    private val podcastDao: PodcastDao,
    private val playbackPositionDao: PlaybackPositionDao,
    private val downloadDao: DownloadDao,
    private val downloadManager: DownloadManager,
    private val settingsManager: SettingsManager
) : ViewModel() {

    companion object {
        private const val TAG = "PodcastViewModel"
        private const val PLAYER_DIAG_TAG = "PodcastPlayerDiag"
        private const val SEARCH_DEBOUNCE_MS = 500L
    }

    private val subscriptionManager = SubscriptionManager(application, podcastDao)
    private val repository = PodcastRepository(
        com.calmcast.podcast.api.ItunesApiService(createCachedHttpClient()),
        subscriptionManager,
        podcastDao,
        playbackPositionDao
    )

    private val episodeArchiveManager = EpisodeArchiveManager(application)

    private val _archivedEpisodes = mutableStateOf<List<Episode>>(emptyList())
    val archivedEpisodes: State<List<Episode>> = _archivedEpisodes

    private val _showArchivedEpisodes = mutableStateOf(false)
    val showArchivedEpisodes: State<Boolean> = _showArchivedEpisodes

    private val _episodeSortOrder = mutableStateOf(EpisodeSortOrder.NEWEST_FIRST)
    val episodeSortOrder: State<EpisodeSortOrder> = _episodeSortOrder

    private val nowPlayingStorage: NowPlayingStorage by lazy {
        (application as CalmCastApplication).nowPlayingStorage
    }

    private val _subscriptions = mutableStateOf<List<Podcast>>(emptyList())
    val subscriptions: State<List<Podcast>> = _subscriptions

    private val _searchResults = mutableStateOf<List<Podcast>>(emptyList())
    val searchResults: State<List<Podcast>> = _searchResults

    private val _searchQuery = mutableStateOf("")
    val searchQuery: State<String> = _searchQuery

    private val _isLoading = mutableStateOf(false)
    val isLoading: State<Boolean> = _isLoading

    private val _errorMessage = mutableStateOf<String?>(null)

    private val _currentPodcastDetails = mutableStateOf<PodcastWithEpisodes?>(null)
    val currentPodcastDetails: State<PodcastWithEpisodes?> = _currentPodcastDetails

    private val _metadataLoading = mutableStateOf(false)

    private val _episodesLoading = mutableStateOf(false)
    val episodesLoading: State<Boolean> = _episodesLoading

    private val _detailError = mutableStateOf<Pair<Int, String>?>(null)
    val detailError: State<Pair<Int, String>?> = _detailError

    private val _downloads = mutableStateOf<List<Download>>(emptyList())
    val downloads: State<List<Download>> = _downloads

    private val _playbackPositions = mutableStateOf<Map<String, PlaybackPosition>>(emptyMap())
    val playbackPositions: State<Map<String, PlaybackPosition>> = _playbackPositions

    // Playback state
    private val _currentEpisode = mutableStateOf<Episode?>(null)
    val currentEpisode: State<Episode?> = _currentEpisode

    private val _currentArtworkUri = mutableStateOf<Uri?>(null)
    val currentArtworkUri: State<Uri?> = _currentArtworkUri

    private val _isPlaying = mutableStateOf(false)
    val isPlaying: State<Boolean> = _isPlaying

    private val _currentPosition = mutableLongStateOf(0L)
    val currentPosition: State<Long> = _currentPosition

    private val _duration = mutableLongStateOf(0L)
    val duration: State<Long> = _duration

    private val _isPlayerReady = mutableStateOf(false)

    private val _isBuffering = mutableStateOf(false)
    val isBuffering: State<Boolean> = _isBuffering

    private val _showFullPlayer = mutableStateOf(false)
    val showFullPlayer: State<Boolean> = _showFullPlayer

    private val _playbackError = mutableStateOf<PlaybackError?>(null)
    val playbackError: State<PlaybackError?> = _playbackError

    private var mediaController: MediaController? = null
    private lateinit var playerListener: Player.Listener
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var positionUpdateJob: Job? = null

    // Settings
    private val _isPictureInPictureEnabled = mutableStateOf(false)
    val isPictureInPictureEnabled: State<Boolean> = _isPictureInPictureEnabled

    private val _isAutoDownloadEnabled = mutableStateOf(false)
    val isAutoDownloadEnabled: State<Boolean> = _isAutoDownloadEnabled

    private val _skipSeconds = mutableIntStateOf(10)
    val skipSeconds: State<Int> = _skipSeconds

    private val _isKeepScreenOnEnabled = mutableStateOf(false)
    val isKeepScreenOnEnabled: State<Boolean> = _isKeepScreenOnEnabled

    private val _removeHorizontalDividers = mutableStateOf(false)
    val removeHorizontalDividers: State<Boolean> = _removeHorizontalDividers

    private val _sleepTimerEnabled = mutableStateOf(false)
    val sleepTimerEnabled: State<Boolean> = _sleepTimerEnabled

    private val _sleepTimerMinutes = mutableIntStateOf(0)
    val sleepTimerMinutes: State<Int> = _sleepTimerMinutes

    private val _isSleepTimerActive = mutableStateOf(false)
    val isSleepTimerActive: State<Boolean> = _isSleepTimerActive

    private val _sleepTimerRemainingSeconds = mutableLongStateOf(0L)
    val sleepTimerRemainingSeconds: State<Long> = _sleepTimerRemainingSeconds

    private val _downloadLocation = mutableStateOf(DownloadLocation.INTERNAL)
    val downloadLocation: State<DownloadLocation> = _downloadLocation

    private val _isExternalStorageAvailable = mutableStateOf(false)
    val isExternalStorageAvailable: State<Boolean> = _isExternalStorageAvailable

    private val _isAddingRSSFeed = mutableStateOf(false)
    val isAddingRSSFeed: State<Boolean> = _isAddingRSSFeed

    private val _playbackSpeed = mutableStateOf(1f)
    val playbackSpeed: State<Float> = _playbackSpeed

    private val _isAutoPlayNextEpisodeEnabled = mutableStateOf(false)
    val isAutoPlayNextEpisodeEnabled: State<Boolean> = _isAutoPlayNextEpisodeEnabled

    private val _isWiFiOnlyDownloadsEnabled = mutableStateOf(false)
    val isWiFiOnlyDownloadsEnabled: State<Boolean> = _isWiFiOnlyDownloadsEnabled

    private val _isFetchingLatestEpisodes = mutableStateOf(false)
    val isFetchingLatestEpisodes: State<Boolean> = _isFetchingLatestEpisodes

    private var searchJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var lastSaveTime: Long = 0L
    private val SAVE_INTERVAL_MS = 5000L // 5 seconds; limit position loss after an abrupt app close

    private enum class AutoplayContext {
        PODCAST,
        DOWNLOADS
    }

    private var lastAutoplayContext: AutoplayContext = AutoplayContext.PODCAST

    private fun createCachedHttpClient(): OkHttpClient {
        val cacheDir = File(application.cacheDir, "http_rss_cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val cache = Cache(cacheDir, 50L * 1024 * 1024) // 50MB

        return OkHttpClient.Builder()
            .cache(cache)
            .addInterceptor(Interceptor { chain ->
                val requestWithUserAgent = chain.request().newBuilder()
                    .header("User-Agent", "CalmCast/1.0 (Android; Podcast Player)")
                    .build()
                chain.proceed(requestWithUserAgent)
            })
            .addInterceptor(HttpLoggingInterceptor { message ->

            }.apply {
                level = HttpLoggingInterceptor.Level.BODY
            })
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    init {
        cleanupInvalidDownloads()
        loadInitialData()
        restoreState() // Restore playback state on cold start
        observeDownloads()
        initializeMediaController()
        registerPlaybackServiceErrorCallback()
        loadSettings()
    }

    private fun cleanupInvalidDownloads() {
        viewModelScope.launch {
            try {
                downloadDao.deleteInvalidDownloads()
            } catch (e: Exception) {
                Log.e(TAG, "Error cleaning up invalid downloads", e)
            }
        }
    }

    private fun loadSettings() {
        _isPictureInPictureEnabled.value = settingsManager.isPictureInPictureEnabledSync()
        _skipSeconds.intValue = settingsManager.getSkipSecondsSync()
        _isAutoDownloadEnabled.value = settingsManager.isAutoDownloadEnabled()
        _isKeepScreenOnEnabled.value = settingsManager.isKeepScreenOnEnabledSync()
        _removeHorizontalDividers.value = settingsManager.removeHorizontalDividersSync()
        _sleepTimerEnabled.value = settingsManager.isSleepTimerEnabledSync()
        _sleepTimerMinutes.intValue = settingsManager.getSleepTimerMinutesSync()
        _isSleepTimerActive.value = settingsManager.isSleepTimerActiveSync()
        _downloadLocation.value = settingsManager.getDownloadLocationSync()
        _playbackSpeed.value = settingsManager.getPlaybackSpeedSync()
        _isExternalStorageAvailable.value = StorageManager.isExternalStorageAvailable(application)
        _isWiFiOnlyDownloadsEnabled.value = settingsManager.isWiFiOnlyDownloadsEnabledSync()

        viewModelScope.launch {
            settingsManager.isPictureInPictureEnabled.collect {
                _isPictureInPictureEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.skipSeconds.collect {
                _skipSeconds.intValue = it
            }
        }
        viewModelScope.launch {
            settingsManager.autoDownloadEnabled.collect {
                _isAutoDownloadEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.isKeepScreenOnEnabled.collect {
                _isKeepScreenOnEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.removeHorizontalDividers.collect {
                _removeHorizontalDividers.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.sleepTimerEnabled.collect {
                _sleepTimerEnabled.value = it
                if (!it) {
                    stopSleepTimer()
                }
            }
        }
        viewModelScope.launch {
            settingsManager.sleepTimerMinutes.collect {
                _sleepTimerMinutes.intValue = it
            }
        }
        viewModelScope.launch {
            settingsManager.isSleepTimerActive.collect {
                _isSleepTimerActive.value = it
                if (!it) {
                    stopSleepTimer()
                }
            }
        }
        viewModelScope.launch {
            settingsManager.playbackSpeed.collect {
                _playbackSpeed.value = it
                applyPlaybackSpeed(it)
            }
        }
        viewModelScope.launch {
            settingsManager.isAutoPlayNextEpisodeEnabled.collect {
                _isAutoPlayNextEpisodeEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.isWiFiOnlyDownloadsEnabled.collect {
                _isWiFiOnlyDownloadsEnabled.value = it
            }
        }
    }

    private fun restoreState() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                nowPlayingStorage.load()
            } ?: return@launch

            val episode = snapshot.episode
            val contextType = snapshot.contextType
            val positionMs = snapshot.positionMs
            val speed = snapshot.playbackSpeed
            val artworkUrl = snapshot.artworkUrl

            _currentEpisode.value = episode
            _currentPosition.longValue = positionMs
            _duration.longValue = DateTimeFormatter.parseDuration(episode.duration)?.times(1000L) ?: 0L
            setPlaybackSpeed(speed)

            if (artworkUrl != null) {
                _currentArtworkUri.value = artworkUrl.toUri()
            }

            if (contextType == AutoplayContext.PODCAST.name) {
                lastAutoplayContext = AutoplayContext.PODCAST
                launch {
                    val details = repository.getPodcastDetails(episode.podcastId).first().getOrNull()
                    if (details != null) {
                        _currentPodcastDetails.value = applyEpisodePreferences(details)
                        if (_currentArtworkUri.value == null) {
                            _currentArtworkUri.value = details.podcast.imageUrl?.toUri()
                        }
                    }
                }
            } else {
                lastAutoplayContext = AutoplayContext.DOWNLOADS
            }
        }
    }

    private fun applyEpisodePreferences(details: PodcastWithEpisodes): PodcastWithEpisodes {
        _episodeSortOrder.value = settingsManager.getEpisodeSortOrder(details.podcast.id)
        val archivedIds = episodeArchiveManager.getArchivedEpisodes(details.podcast.id)
            .map { it.id }
            .toSet()
        val activeEpisodes = details.episodes.filterNot { it.id in archivedIds }
        val sortedEpisodes = when (settingsManager.getEpisodeSortOrder(details.podcast.id)) {
            EpisodeSortOrder.NEWEST_FIRST -> activeEpisodes.sortedByDescending { it.publishDateMillis }
            EpisodeSortOrder.OLDEST_FIRST -> activeEpisodes.sortedBy { it.publishDateMillis }
        }
        _archivedEpisodes.value = episodeArchiveManager.getArchivedEpisodes(details.podcast.id)
        return details.copy(episodes = sortedEpisodes)
    }

    fun setEpisodeSortOrder(podcastId: String, order: EpisodeSortOrder) {
        settingsManager.setEpisodeSortOrder(podcastId, order)
        val details = _currentPodcastDetails.value
        if (details?.podcast?.id == podcastId) {
            _currentPodcastDetails.value = applyEpisodePreferences(
                details.copy(episodes = details.episodes + _archivedEpisodes.value)
            )
        }
    }

    fun setShowArchivedEpisodes(show: Boolean) {
        _showArchivedEpisodes.value = show
    }

    fun archiveEpisode(episode: Episode) = archiveEpisodes(listOf(episode))

    fun archiveEpisodes(episodes: List<Episode>) {
        if (episodes.isEmpty()) return
        val podcastId = episodes.first().podcastId
        val samePodcastEpisodes = episodes.filter { it.podcastId == podcastId }.distinctBy { it.id }
        if (samePodcastEpisodes.isEmpty()) return
        episodeArchiveManager.archiveAll(samePodcastEpisodes)
        _archivedEpisodes.value = episodeArchiveManager.getArchivedEpisodes(podcastId)
        val details = _currentPodcastDetails.value
        if (details?.podcast?.id == podcastId) {
            _currentPodcastDetails.value = applyEpisodePreferences(
                details.copy(episodes = details.episodes + samePodcastEpisodes)
            )
        }
    }

    fun restoreArchivedEpisode(episode: Episode) {
        episodeArchiveManager.restore(episode.id)
        _archivedEpisodes.value = episodeArchiveManager.getArchivedEpisodes(episode.podcastId)
        val details = _currentPodcastDetails.value
        if (details?.podcast?.id == episode.podcastId) {
            _currentPodcastDetails.value = applyEpisodePreferences(
                details.copy(episodes = details.episodes + episode)
            )
        }
    }

    private fun persistSnapshot() {
        val episode = _currentEpisode.value ?: return
        val position = _currentPosition.longValue
        val speed = _playbackSpeed.value
        val context = lastAutoplayContext.name
        val artwork = _currentArtworkUri.value?.toString()

        viewModelScope.launch(Dispatchers.IO) {
            nowPlayingStorage.save(
                PodcastSnapshot(
                    episode = episode,
                    contextType = context,
                    positionMs = position,
                    playbackSpeed = speed,
                    artworkUrl = artwork
                )
            )
        }
    }

    private inner class PlayerListener : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            Log.d(PLAYER_DIAG_TAG, "PlayerListener.onIsPlayingChanged($isPlaying) full=${_showFullPlayer.value} episode=${_currentEpisode.value?.id} position=${mediaController?.currentPosition} state=${mediaController?.playbackState}")
            _isPlaying.value = isPlaying
            if (isPlaying) {
                // Playback can be started by an external media button (for example,
                // when wired headphones are connected). Bring the player controls
                // into view so playback never starts without an accessible UI.
                if (_currentEpisode.value != null) {
                    _showFullPlayer.value = true
                }
                startPositionUpdates()
            } else {
                stopPositionUpdates()

                // Read the position directly from the player before saving. The
                // periodic UI position ticker may be up to 500 ms behind, and a
                // pause event is the best opportunity to persist the exact value.
                val position = mediaController?.currentPosition
                    ?: _currentPosition.longValue
                if (position >= 0L) {
                    _currentPosition.longValue = position
                }
                val episodeId = _currentEpisode.value?.id
                if (episodeId != null && position > 0L) {
                    viewModelScope.launch(Dispatchers.IO) {
                        repository.savePlaybackPosition(episodeId, position)
                        persistSnapshot()
                    }
                } else {
                    persistSnapshot()
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            Log.d(PLAYER_DIAG_TAG, "PlayerListener.onPlaybackStateChanged($playbackState) full=${_showFullPlayer.value} playing=${mediaController?.isPlaying} playWhenReady=${mediaController?.playWhenReady} items=${mediaController?.mediaItemCount} episode=${_currentEpisode.value?.id}")
            _isPlayerReady.value = playbackState == Player.STATE_READY
            _isBuffering.value = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_ENDED) {
                val completedEpisode = _currentEpisode.value
                var handled = false
                if (settingsManager.isAutoPlayNextEpisodeEnabledSync()) {
                    when (lastAutoplayContext) {
                        AutoplayContext.PODCAST -> {
                            val episodes = _currentPodcastDetails.value?.episodes
                            val currentId = completedEpisode?.id
                            val currentIndex = episodes?.indexOfFirst { it.id == currentId } ?: -1
                            val nextEpisode = if (currentIndex >= 0) episodes?.getOrNull(currentIndex + 1) else null
                            if (nextEpisode != null) {
                                playEpisode(nextEpisode, restart = true, context = AutoplayContext.PODCAST)
                                handled = true
                            }
                        }
                        AutoplayContext.DOWNLOADS -> {
                            val downloadsOrdered = _downloads.value
                                .filter { download ->
                                    download.status.name != "DELETED" &&
                                            download.episode.id.isNotBlank() &&
                                            download.episode.title.isNotBlank() &&
                                            download.episode.audioUrl.isNotBlank()
                                }
                                .sortedByDescending { it.episode.publishDateMillis }

                            val currentId = completedEpisode?.id
                            val currentIndex = downloadsOrdered.indexOfFirst { it.episode.id == currentId }
                            val nextDownload = if (currentIndex >= 0) downloadsOrdered.getOrNull(currentIndex + 1) else null
                            if (nextDownload != null) {
                                playEpisode(nextDownload.episode, restart = true, context = AutoplayContext.DOWNLOADS)
                                handled = true
                            }
                        }
                    }
                }
                completedEpisode?.let { archiveEpisode(it) }
                if (handled) {
                    return
                }
            }

            // A paused player can report STATE_IDLE on some devices even while
            // retaining its current media item. Keep the episode in that case so
            // FullPlayerScreen remains visible and the user can resume playback.
            // Only clear the current episode when the player has no media item,
            // or when the episode has genuinely reached the end.
            val hasCurrentMediaItem = (mediaController?.mediaItemCount ?: 0) > 0
            if (playbackState == Player.STATE_ENDED ||
                (playbackState == Player.STATE_IDLE && !hasCurrentMediaItem)
            ) {
                Log.d(PLAYER_DIAG_TAG, "Clearing current episode: state=$playbackState hasCurrentMediaItem=$hasCurrentMediaItem full=${_showFullPlayer.value}")
                _currentEpisode.value = null
                stopPositionUpdates()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            Log.d(PLAYER_DIAG_TAG, "PlayerListener.onMediaItemTransition(mediaId=${mediaItem?.mediaId}, reason=$reason) full=${_showFullPlayer.value}")
            handleMediaItemChange(mediaItem)
        }
    }

    private fun handleMediaItemChange(mediaItem: MediaItem?) {
        val controller = mediaController ?: return
        if (mediaItem == null) {
            if (_currentEpisode.value != null && controller.playbackState == Player.STATE_IDLE) {
                val restoredEp = _currentEpisode.value!!
                val restoredPos = _currentPosition.longValue
                preparePlayerForRestoredItem(restoredEp, restoredPos)
                return
            }
            return
        }

        val mediaId = mediaItem.mediaId

        // 1) Prefer a fully populated episode from downloads
        val fromDownload = _downloads.value.find { it.episode.id == mediaId }?.episode
        if (fromDownload != null) {
            _currentEpisode.value = fromDownload
            return
        }

        // 2) Fall back to the currently loaded podcast details, if present
        val fromCurrentPodcast = _currentPodcastDetails.value?.episodes?.find { it.id == mediaId }
        if (fromCurrentPodcast != null) {
            _currentEpisode.value = fromCurrentPodcast
            return
        }

        val extras = mediaItem.mediaMetadata.extras
        if (extras != null && extras.containsKey("episodeId")) {
            val reconstructedEpisode = Episode(
                id = extras.getString("episodeId") ?: "",
                podcastId = extras.getString("podcastId") ?: "",
                podcastTitle = extras.getString("podcastTitle") ?: "",
                title = mediaItem.mediaMetadata.title.toString(),
                description = extras.getString("description"),
                publishDate = extras.getString("publishDate") ?: "",
                publishDateMillis = extras.getLong("publishDateMillis"),
                duration = extras.getString("duration") ?: "",
                audioUrl = extras.getString("audioUrl") ?: "",
                downloadedPath = extras.getString("downloadedPath")
            )
            _currentEpisode.value = reconstructedEpisode
            _currentArtworkUri.value = mediaItem.mediaMetadata.artworkUri
            return
        }

        // 4) If we still can't map this media item to a known episode, stop playback
        controller.stop()
        _isPlaying.value = false
        _currentEpisode.value = null
        stopPositionUpdates()
    }

    private fun preparePlayerForRestoredItem(episode: Episode, startPositionMs: Long) {
        val controller = mediaController ?: return

        // Ensure we have correct URL (downloaded or stream)
        var episodeToPlay = episode
        val download = _downloads.value.find { it.episode.id == episode.id }
        if (download?.downloadUri != null) {
            episodeToPlay = episode.copy(audioUrl = download.downloadUri)
        } else if (episode.downloadedPath != null) {
            episodeToPlay = episode.copy(audioUrl = episode.downloadedPath)
        }

        val artworkUri = _currentArtworkUri.value

        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(episode.podcastTitle)
            .setArtworkUri(artworkUri)
            .setExtras(android.os.Bundle().apply {
                putString("episodeId", episode.id)
                putString("podcastId", episode.podcastId)
                putString("podcastTitle", episode.podcastTitle)
                putString("description", episode.description)
                putString("publishDate", episode.publishDate)
                putLong("publishDateMillis", episode.publishDateMillis)
                putString("duration", episode.duration)
                putString("audioUrl", episode.audioUrl)
                putString("downloadedPath", episode.downloadedPath)
            })
            .build()

        val mediaItem = MediaItem.Builder()
            .setUri(episodeToPlay.audioUrl)
            .setMediaId(episode.id)
            .setMediaMetadata(mediaMetadata)
            .build()

        controller.setMediaItem(mediaItem, startPositionMs)
        controller.prepare()
        controller.pause() // Start paused on restore

        // Restore speed
        val params = PlaybackParameters(_playbackSpeed.value)
        controller.playbackParameters = params
    }

    private fun initializeMediaController() {
        Log.d(PLAYER_DIAG_TAG, "initializeMediaController() starting")
        playerListener = PlayerListener()
        val sessionToken = SessionToken(application, ComponentName(application, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(application, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = controllerFuture?.get() ?: return@addListener
            mediaController = controller
            Log.d(PLAYER_DIAG_TAG, "MediaController connected state=${controller.playbackState} playing=${controller.isPlaying} playWhenReady=${controller.playWhenReady} items=${controller.mediaItemCount} currentId=${controller.currentMediaItem?.mediaId}")
            controller.addListener(playerListener)

            if (controller.playbackState != Player.STATE_IDLE && controller.currentMediaItem != null) {
                // Player is already alive (service running), sync UI to it
                _currentPosition.longValue = controller.currentPosition
                _duration.longValue = controller.duration
                _isPlaying.value = controller.isPlaying
                _isBuffering.value = controller.playbackState == Player.STATE_BUFFERING
                handleMediaItemChange(controller.currentMediaItem)
            } else {
                // Player is fresh/idle. If we restored state, push it to player now.
                val restoredEp = _currentEpisode.value
                if (restoredEp != null) {
                    preparePlayerForRestoredItem(restoredEp, _currentPosition.longValue)
                }
            }

            if (controller.isPlaying) {
                startPositionUpdates()
            } else {
                stopPositionUpdates()
            }
        }, MoreExecutors.directExecutor())
    }

    private fun observeDownloads() {
        var lastLoadedIds: Set<String> = emptySet()
        downloadManager.downloads.onEach { downloadList ->
            _downloads.value = downloadList

            val currentIds = downloadList.map { it.episode.id }.toSet()
            if (currentIds != lastLoadedIds && currentIds.isNotEmpty()) {
                lastLoadedIds = currentIds
                try {
                    val positions = playbackPositionDao.getPlaybackPositions(currentIds.toList())
                    val newPositions = positions.associateBy { it.episodeId }
                    _playbackPositions.value = newPositions + _playbackPositions.value
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading playback positions for downloads", e)
                }
            }
        }.launchIn(viewModelScope)
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = viewModelScope.launch {
            while (_isPlaying.value) {
                _currentPosition.longValue = mediaController?.currentPosition ?: 0L
                _duration.longValue = mediaController?.duration ?: 0L

                if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                    val currentTime = System.currentTimeMillis()
                    if (currentTime - lastSaveTime >= SAVE_INTERVAL_MS) {
                        lastSaveTime = currentTime
                        val episodeId = _currentEpisode.value!!.id
                        val position = _currentPosition.longValue
                        repository.savePlaybackPosition(
                            episodeId = episodeId,
                            position = position
                        )
                        val updatedPosition = PlaybackPosition(
                            episodeId = episodeId,
                            position = position,
                            lastPlayed = currentTime
                        )
                        _playbackPositions.value = _playbackPositions.value + (episodeId to updatedPosition)

                        // Persist snapshot periodically
                        persistSnapshot()
                    }
                }
                delay(500)
            }
        }
    }

    private fun stopPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = null
    }

    private fun loadInitialData() {
        _isLoading.value = true
        viewModelScope.launch {
            try {
                // Load from database immediately
                val cachedPodcasts = subscriptionManager.getSubscriptions()
                _subscriptions.value = cachedPodcasts.sortedBy { it.title }
                _isLoading.value = false

                // Run refresh in background
                _isFetchingLatestEpisodes.value = true
                val refreshedPodcasts = refreshSubscribedPodcastEpisodes()
                _subscriptions.value = refreshedPodcasts.sortedBy { it.title }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading initial data", e)
                _errorMessage.value = e.message
            } finally {
                _isFetchingLatestEpisodes.value = false
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query

        searchJob?.cancel()

        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _isLoading.value = false
        } else {
            searchJob = viewModelScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                _isLoading.value = true
                repository.searchPodcasts(query).collect { result ->
                    result.onSuccess { podcasts ->
                        _searchResults.value = podcasts
                        _isLoading.value = false
                    }.onFailure { exception ->
                        _errorMessage.value = exception.message
                        _isLoading.value = false
                    }
                }
            }
        }
    }

    fun subscribeToPodcast(podcast: Podcast) {
        viewModelScope.launch {
            repository.subscribeToPodcast(podcast).onSuccess {
                if (!_subscriptions.value.any { it.id == podcast.id }) {
                    val updatedList = (_subscriptions.value + podcast).sortedBy { it.title }
                    _subscriptions.value = updatedList
                }
            }.onFailure { _errorMessage.value = it.message }
        }
    }

    fun unsubscribeFromPodcast(podcastId: String) {
        viewModelScope.launch {
            repository.unsubscribeFromPodcast(podcastId).onSuccess {
                _subscriptions.value = _subscriptions.value.filter { it.id != podcastId }
            }.onFailure { error ->
                Log.e(TAG, "unsubscribeFromPodcast failed for $podcastId", error)
                _errorMessage.value = error.message
            }
        }
    }

    fun subscribeToRSSUrl(feedUrl: String, onResult: (Result<Podcast>) -> Unit = {}) {
        if (_isAddingRSSFeed.value) return
        _isAddingRSSFeed.value = true
        viewModelScope.launch {
            try {
                val result = repository.subscribeToRSSUrl(feedUrl)
                result.onSuccess { podcast ->
                    if (!_subscriptions.value.any { it.id == podcast.id }) {
                        val updatedList = (_subscriptions.value + podcast).sortedBy { it.title }
                        _subscriptions.value = updatedList
                    }
                }.onFailure {
                    _errorMessage.value = it.message
                }
                onResult(result)
            } finally {
                _isAddingRSSFeed.value = false
            }
        }
    }

    fun isSubscribed(podcastId: String): Boolean = _subscriptions.value.any { it.id == podcastId }

    fun fetchPodcastDetails(podcastId: String) {
        _metadataLoading.value = true
        _episodesLoading.value = true
        _detailError.value = null
        viewModelScope.launch {
            var podcast = podcastDao.getPodcast(podcastId)

            if (podcast == null) {
                val searchResult = _searchResults.value.find { it.id == podcastId }
                if (searchResult != null) {
                    podcastDao.insertPodcast(searchResult)
                    podcast = searchResult
                } else {
                    Log.e(TAG, "Podcast not found in search results either")
                }
            }

            _currentPodcastDetails.value = PodcastWithEpisodes(podcast, emptyList())
            _metadataLoading.value = false

            try {
                repository.getPodcastDetails(podcastId).collect { result ->
                    result.onSuccess { podcastWithEpisodes ->
                        if (podcastWithEpisodes != null) {
                            _currentPodcastDetails.value = applyEpisodePreferences(podcastWithEpisodes)

                            val episodeIds = _currentPodcastDetails.value?.episodes?.map { it.id }.orEmpty()
                            val positions = playbackPositionDao.getPlaybackPositions(episodeIds)
                            _playbackPositions.value =
                                _playbackPositions.value + positions.associateBy { it.episodeId }

                            if (podcastWithEpisodes.episodes.isNotEmpty()) {
                                podcastDao.updateLastSeenEpisodeId(
                                    podcast.id,
                                    podcastWithEpisodes.episodes[0].id
                                )
                            }

                            if (podcast.newEpisodeCount > 0) {
                                podcastDao.updateNewEpisodeCount(podcast.id, 0)

                                val index = _subscriptions.value.indexOf(podcast)
                                if (index != -1) {
                                    // get updated podcast from database
                                    val updatedPod = podcastDao.getPodcast(podcast.id)

                                    _subscriptions.value =
                                        _subscriptions.value.toMutableList().apply {
                                            set(index, updatedPod)
                                        }
                                }
                            }
                        }
                        _episodesLoading.value = false
                    }.onFailure { exception ->
                        Log.e(TAG, "Error fetching episodes", exception)
                        when (exception) {
                            is FeedNotFoundException -> _detailError.value = 404 to "Podcast feed not found"
                            is FeedGoneException -> {
                                // Check if it's a 403 error
                                val errorCode = if (exception.message?.contains("403") == true) 403 else 410
                                val message = exception.message ?: "Podcast feed unavailable"
                                _detailError.value = errorCode to message
                            }
                            else -> _errorMessage.value = exception.message
                        }
                        _episodesLoading.value = false
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception in fetchPodcastDetails", e)
                _errorMessage.value = e.message
                _episodesLoading.value = false
            }
        }
    }

    fun refreshPodcastEpisodes(podcastId: String) {
        _episodesLoading.value = true
        viewModelScope.launch {
            try {
                // Invalidate cache for this specific podcast (refresh button clicked)
                repository.invalidatePodcastEpisodeCache(podcastId)
                repository.getPodcastDetails(podcastId).collect { result ->
                    result.onSuccess { podcastWithEpisodes ->
                        if (podcastWithEpisodes != null) {
                            _currentPodcastDetails.value = applyEpisodePreferences(podcastWithEpisodes)
                            // Load playback positions for the refreshed episodes
                            val episodeIds = _currentPodcastDetails.value?.episodes?.map { it.id }.orEmpty()
                            val positions = playbackPositionDao.getPlaybackPositions(episodeIds)
                            _playbackPositions.value = _playbackPositions.value + positions.associateBy { it.episodeId }
                        }
                        _episodesLoading.value = false
                    }.onFailure { exception ->
                        _errorMessage.value = "Failed to refresh episodes: ${exception.message}"
                        _episodesLoading.value = false
                    }
                }
            } catch (e: Exception) {
                _errorMessage.value = "Error refreshing episodes: ${e.message}"
                _episodesLoading.value = false
            }
        }
    }

    fun reloadData() {
        loadInitialData()
    }

    private suspend fun refreshSubscribedPodcastEpisodes(): List<Podcast> {
        return try {
            // Invalidate cache for all podcasts (app init/foreground)
            repository.invalidateAllEpisodeCache()
            var subscribedPodcasts = repository.getSubscribedPodcasts().first().getOrNull() ?: emptyList()

            // Fetch all podcast details concurrently
            coroutineScope {
                subscribedPodcasts.map { podcast ->
                    async {
                        try {
                            val episodes = repository.getPodcastDetails(podcast.id).first().getOrNull()?.episodes

                            episodes?.let {
                                val archivedIds = episodeArchiveManager.getArchivedEpisodes(podcast.id)
                                    .map { archived -> archived.id }
                                    .toSet()
                                val activeEpisodes = it.filterNot { episode -> episode.id in archivedIds }
                                var index = 0
                                val lastSeenIndex = it.indexOfFirst { ep -> ep.id == podcast.lastSeenEpisodeId }
                                if (lastSeenIndex >= 0) {
                                    index = it.take(lastSeenIndex).count { ep -> ep.id !in archivedIds }
                                    podcastDao.updateNewEpisodeCount(podcast.id, index)
                                }

                                if (settingsManager.isAutoDownloadEnabled() && index > 0) {
                                    // Check WiFi requirement if enabled
                                    val shouldDownload = if (settingsManager.isWiFiOnlyDownloadsEnabledSync()) {
                                        com.calmcast.podcast.util.NetworkUtil.isConnectedToWiFi(application)
                                    } else {
                                        true
                                    }

                                    if (shouldDownload) {
                                        val newEpisodes = activeEpisodes.slice(0 until index)

                                        newEpisodes.forEach { episode ->
                                            val existingDownload = _downloads.value.find { dl -> dl.episode.id == episode.id }
                                            // Only auto-download if:
                                            // 1. No record exists (never attempted)
                                            // 2. Status is not DELETED (user didn't explicitly delete it)
                                            if (existingDownload == null || existingDownload.status.name != "DELETED") {
                                                if (existingDownload?.status?.name !in listOf("DOWNLOADING", "DOWNLOADED", "PAUSED")) {
                                                    downloadManager.startDownload(episode)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Exception refreshing episodes for ${podcast.title}", e)
                        }
                    }
                }.awaitAll()
            }
            // After updating newEpisodeCount in database, refetch podcasts to get fresh data
            subscribedPodcasts = repository.getSubscribedPodcasts().first().getOrNull() ?: emptyList()
            subscribedPodcasts
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing all podcast episodes", e)
            emptyList()
        }
    }

    fun playEpisodeFromPodcast(episode: Episode, restart: Boolean = false) {
        playEpisode(episode, restart, AutoplayContext.PODCAST)
    }

    fun playEpisodeFromDownloads(episode: Episode, restart: Boolean = false) {
        playEpisode(episode, restart, AutoplayContext.DOWNLOADS)
    }

    private fun playEpisode(
        episode: Episode,
        restart: Boolean = false,
        context: AutoplayContext,
        autoPlay: Boolean = true,
        showFullPlayer: Boolean = true
    ) {
        lastAutoplayContext = context

        viewModelScope.launch {
            if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
            }

            var episodeToPlay = episode

            val download = _downloads.value.find { it.episode.id == episode.id }
            if (download?.downloadUri != null) {
                episodeToPlay = episode.copy(audioUrl = download.downloadUri)
            } else if (episode.downloadedPath != null) {
                episodeToPlay = episode.copy(audioUrl = episode.downloadedPath)
            }

            var details = currentPodcastDetails.value
            if (details == null || details.podcast.id != episode.podcastId) {
                // Fetch podcast details if not available
                details = repository.getPodcastDetails(episode.podcastId).first().getOrNull()
                if (details != null && context == AutoplayContext.PODCAST) {
                    _currentPodcastDetails.value = details
                }
            }

            var lastPosition = 0L
            if (!restart) {
                lastPosition = repository.getPlaybackPosition(episode.id)?.position ?: 0L
                val durationInSeconds = DateTimeFormatter.parseDuration(episode.duration)
                if (durationInSeconds != null && lastPosition > 0) {
                    val durationInMilliseconds = durationInSeconds * 1000
                    if (lastPosition.toDouble() / durationInMilliseconds > 0.99) {
                        lastPosition = 0L
                    }
                }
            }

            val artworkUri = details?.podcast?.imageUrl?.toUri()
            _currentArtworkUri.value = artworkUri

            val mediaMetadata = MediaMetadata.Builder()
                .setTitle(episode.title)
                .setArtist(details?.podcast?.title)
                .setArtworkUri(artworkUri)
                .setExtras(android.os.Bundle().apply {
                    putString("episodeId", episode.id)
                    putString("podcastId", episode.podcastId)
                    putString("podcastTitle", details?.podcast?.title ?: episode.podcastTitle)
                    putString("description", episode.description)
                    putString("publishDate", episode.publishDate)
                    putLong("publishDateMillis", episode.publishDateMillis)
                    putString("duration", episode.duration)
                    putString("audioUrl", episode.audioUrl)
                    putString("downloadedPath", episode.downloadedPath)
                })
                .build()

            val mediaItem = MediaItem.Builder()
                .setUri(episodeToPlay.audioUrl)
                .setMediaId(episode.id)
                .setMediaMetadata(mediaMetadata)
                .build()

            mediaController?.setMediaItem(mediaItem, lastPosition)
            mediaController?.prepare()

            if (autoPlay) {
                mediaController?.play()
                if (settingsManager.isSleepTimerEnabledSync() && settingsManager.getSleepTimerMinutesSync() > 0) {
                    startSleepTimer()
                }
            } else {
                mediaController?.pause()
            }

            _currentEpisode.value = episodeToPlay
            _showFullPlayer.value = showFullPlayer
            persistSnapshot()
        }
    }

    fun togglePlayPause() {
        Log.d(PLAYER_DIAG_TAG, "togglePlayPause() before playing=${_isPlaying.value} full=${_showFullPlayer.value} position=${mediaController?.currentPosition} state=${mediaController?.playbackState}")
        if (_isPlaying.value) {
            mediaController?.pause()
        } else {
            mediaController?.play()
        }
        if (!_isPlaying.value && _currentEpisode.value != null && _currentPosition.longValue > 0) {
            viewModelScope.launch {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
    }

    fun seekForward() {
        val newPosition = (mediaController?.currentPosition ?: 0L) + (_skipSeconds.intValue * 1000L)
        mediaController?.seekTo(newPosition)
        saveCurrentPosition()
    }

    fun seekBackward() {
        val newPosition = (mediaController?.currentPosition ?: 0L) - (_skipSeconds.intValue * 1000L)
        mediaController?.seekTo(newPosition)
        saveCurrentPosition()
    }

    private fun saveCurrentPosition() {
        if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
            viewModelScope.launch {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
        saveCurrentPosition()
    }

    fun showFullPlayer() {
        Log.d(PLAYER_DIAG_TAG, "showFullPlayer() called; was=${_showFullPlayer.value}")
        _showFullPlayer.value = true
    }

    fun minimizePlayer() {
        Log.w(PLAYER_DIAG_TAG, "minimizePlayer() called; was=${_showFullPlayer.value} playing=${_isPlaying.value} position=${mediaController?.currentPosition}", Throwable("minimizePlayer call stack"))
        _showFullPlayer.value = false
    }

    fun downloadEpisode(episode: Episode) {
        downloadManager.startDownload(episode)
    }

    fun pauseDownload(episodeId: String) {
        downloadManager.pauseDownload(episodeId)
    }

    fun cancelDownload(episodeId: String) {
        downloadManager.cancelDownload(episodeId)
    }

    fun resumeDownload(episodeId: String) {
        downloadManager.resumeDownload(episodeId)
    }

    fun deleteEpisode(episode: Episode) {
        downloadManager.deleteDownload(episode)
    }

    fun clearPlaybackError() {
        _playbackError.value = null
    }

    fun clearPodcastDetails() {
        _currentPodcastDetails.value = null
        _detailError.value = null
    }

    fun setPictureInPictureEnabled(enabled: Boolean) {
        settingsManager.setPictureInPictureEnabled(enabled)
    }

    fun setAutoDownloadEnabled(enabled: Boolean) {
        settingsManager.setAutoDownloadEnabled(enabled)
    }

    fun setSkipSeconds(seconds: Int) {
        settingsManager.setSkipSeconds(seconds)
    }

    fun setKeepScreenOnEnabled(enabled: Boolean) {
        settingsManager.setKeepScreenOnEnabled(enabled)
    }

    fun setRemoveHorizontalDividers(enabled: Boolean) {
        settingsManager.setRemoveHorizontalDividers(enabled)
    }

    fun setSleepTimerEnabled(enabled: Boolean) {
        settingsManager.setSleepTimerEnabled(enabled)
    }

    fun setSleepTimerMinutes(minutes: Int) {
        settingsManager.setSleepTimerMinutes(minutes)
        _sleepTimerMinutes.intValue = minutes
    }

    fun setDownloadLocation(location: DownloadLocation) {
        settingsManager.setDownloadLocation(location)
        _downloadLocation.value = location
    }

    fun setPlaybackSpeed(speed: Float) {
        settingsManager.setPlaybackSpeed(speed)
        _playbackSpeed.value = speed
        applyPlaybackSpeed(speed)
    }

    fun cyclePlaybackSpeed() {
        val speeds = SettingsManager.PLAYBACK_SPEEDS
        val currentIndex = speeds.indexOf(_playbackSpeed.value)
        val nextIndex = if (currentIndex >= 0 && currentIndex < speeds.size - 1) currentIndex + 1 else 0
        val nextSpeed = speeds[nextIndex]
        setPlaybackSpeed(nextSpeed)
    }

    private fun applyPlaybackSpeed(speed: Float) {
        if (mediaController != null) {
            val params = PlaybackParameters(speed)
            mediaController?.setPlaybackParameters(params)
        }
    }

    fun startSleepTimer() {
        if (_sleepTimerMinutes.intValue <= 0) return

        _isSleepTimerActive.value = true
        settingsManager.setSleepTimerActive(true)
        _sleepTimerRemainingSeconds.longValue = (_sleepTimerMinutes.intValue * 60).toLong()

        sleepTimerJob?.cancel()
        sleepTimerJob = viewModelScope.launch {
            while (_sleepTimerRemainingSeconds.longValue > 0) {
                delay(1000)
                _sleepTimerRemainingSeconds.longValue -= 1
            }

            if (_sleepTimerRemainingSeconds.longValue <= 0) {
                mediaController?.pause()
                _isSleepTimerActive.value = false
                settingsManager.setSleepTimerActive(false)
                _sleepTimerRemainingSeconds.longValue = 0L
            }
        }
    }

    fun stopSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _isSleepTimerActive.value = false
        settingsManager.setSleepTimerActive(false)
        _sleepTimerRemainingSeconds.longValue = 0L
    }

    fun setAutoPlayEpisodeEnabled(enabled: Boolean) {
        settingsManager.setAutoPlayNextEpisodeEnabled(enabled)
    }

    fun setWiFiOnlyDownloadsEnabled(enabled: Boolean) {
        settingsManager.setWiFiOnlyDownloadsEnabled(enabled)
    }


    private fun registerPlaybackServiceErrorCallback() {
        PlaybackService.setErrorCallback { error ->
            Log.e(
                PLAYER_DIAG_TAG,
                "Playback error code=${error.errorCode} name=${error.errorCodeName} message=${error.message} episode=${_currentEpisode.value?.id} uri=${mediaController?.currentMediaItem?.localConfiguration?.uri}",
                error
            )
            val message = when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> {
                    _playbackError.value = PlaybackError.NetworkError("No internet connection")
                    null
                }
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Server returned an error. Try again later."
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "Unsupported or corrupted audio file."
                else -> "Playback error occurred."
            }
            if (message != null) {
                _playbackError.value = PlaybackError.GeneralError(message)
            }
            _isPlaying.value = false
            _isBuffering.value = false
        }
    }

    override fun onCleared() {
        Log.w(PLAYER_DIAG_TAG, "PodcastViewModel.onCleared episode=${_currentEpisode.value?.id} full=${_showFullPlayer.value} state=${mediaController?.playbackState}")
        super.onCleared()
        mediaController?.removeListener(playerListener)
        PlaybackService.setErrorCallback(null)
        sleepTimerJob?.cancel()
        viewModelScope.launch {
            if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
        controllerFuture?.let {
            MediaController.releaseFuture(it)
        }
        positionUpdateJob?.cancel()
    }
}