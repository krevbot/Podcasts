package com.calmcast.podcast.data

import android.content.Context
import android.content.SharedPreferences
import com.calmcast.podcast.data.PodcastRepository.Episode
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Persists archived feed episodes independently of the in-memory feed cache.
 *
 * Feed refreshes can therefore hide archived episodes without losing the
 * user's archive or allowing an old feed item to reappear in the active list.
 */
class EpisodeArchiveManager(context: Context) {

    private val preferences: SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val episodeListType = object : TypeToken<List<Episode>>() {}.type

    @Synchronized
    fun getArchivedEpisodes(podcastId: String? = null): List<Episode> {
        val json = preferences.getString(KEY_ARCHIVED_EPISODES, null) ?: return emptyList()
        val archived = try {
            gson.fromJson<List<Episode>>(json, episodeListType).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return if (podcastId == null) archived else archived.filter { it.podcastId == podcastId }
    }

    @Synchronized
    fun archive(episode: Episode) = archiveAll(listOf(episode))

    /** Archives a batch with one read, one serialization, and one preference write. */
    @Synchronized
    fun archiveAll(episodes: List<Episode>) {
        if (episodes.isEmpty()) return
        val archivedById = LinkedHashMap<String, Episode>()
        getArchivedEpisodes().forEach { archivedById[it.id] = it }
        episodes.asReversed().forEach { archivedById[it.id] = it }
        val updated = episodes.asReversed().map { it.id }.distinct().mapNotNull { archivedById[it] } +
            archivedById.values.filterNot { existing -> episodes.any { it.id == existing.id } }
        preferences.edit()
            .putString(KEY_ARCHIVED_EPISODES, gson.toJson(updated))
            .apply()
    }

    @Synchronized
    fun restore(episodeId: String) {
        val archived = getArchivedEpisodes().filterNot { it.id == episodeId }
        preferences.edit()
            .putString(KEY_ARCHIVED_EPISODES, gson.toJson(archived))
            .apply()
    }

    @Synchronized
    fun isArchived(episodeId: String): Boolean =
        getArchivedEpisodes().any { it.id == episodeId }

    companion object {
        private const val PREFERENCES_NAME = "podcasts_episode_archive"
        private const val KEY_ARCHIVED_EPISODES = "archived_episodes"
    }
}
