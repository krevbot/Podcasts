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
    fun archive(episode: Episode) {
        val archived = getArchivedEpisodes().filterNot { it.id == episode.id }.toMutableList()
        archived.add(0, episode)
        preferences.edit()
            .putString(KEY_ARCHIVED_EPISODES, gson.toJson(archived))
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
