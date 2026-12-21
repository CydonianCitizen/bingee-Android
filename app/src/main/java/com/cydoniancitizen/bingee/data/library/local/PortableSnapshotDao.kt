package com.cydoniancitizen.bingee.data.library.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

// All user-owned state makes its parent title portable, including history outside the library.
private const val PORTABLE_MEDIA_IDS = """
    SELECT local_media_id FROM library_entries
    UNION SELECT local_media_id FROM media_ratings
    UNION SELECT local_media_id FROM movie_watch_progress
    UNION SELECT local_media_id FROM series_watch_progress
    UNION SELECT local_media_id FROM series_state_overrides
    UNION SELECT local_media_id FROM media_entries WHERE is_favorite = 1
    UNION SELECT s.local_media_id FROM episode_watch_progress p
      JOIN episodes e ON e.local_episode_id = p.local_episode_id
      JOIN seasons s ON s.local_season_id = e.local_season_id
"""

internal data class V4MovieExportRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    val title: String,
    @ColumnInfo(name = "release_year") val releaseYear: Int?,
    @ColumnInfo(name = "is_favorite") val isFavorite: Boolean,
    @ColumnInfo(name = "favorite_added_at") val favoriteAddedAt: Instant?,
    @ColumnInfo(name = "library_added_at") val libraryAddedAt: Instant?,
    @ColumnInfo(name = "movie_watched_at") val movieWatchedAt: Instant?,
    @ColumnInfo(name = "movie_watched_date") val movieWatchedDate: LocalDate?,
    @ColumnInfo(name = "rating_value") val ratingValue: Int?,
    @ColumnInfo(name = "rated_at") val ratedAt: Instant?,
    @ColumnInfo(name = "rating_updated_at") val ratingUpdatedAt: Instant?
)

internal data class V4SeriesExportRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    val title: String,
    @ColumnInfo(name = "release_year") val releaseYear: Int?,
    @ColumnInfo(name = "is_favorite") val isFavorite: Boolean,
    @ColumnInfo(name = "favorite_added_at") val favoriteAddedAt: Instant?,
    @ColumnInfo(name = "library_added_at") val libraryAddedAt: Instant?,
    @ColumnInfo(name = "series_completed_at") val seriesCompletedAt: Instant?,
    @ColumnInfo(name = "series_watched_date") val seriesWatchedDate: LocalDate?,
    @ColumnInfo(name = "is_abandoned") val isAbandoned: Boolean,
    @ColumnInfo(name = "rating_value") val ratingValue: Int?,
    @ColumnInfo(name = "rated_at") val ratedAt: Instant?,
    @ColumnInfo(name = "rating_updated_at") val ratingUpdatedAt: Instant?
)

internal data class V4ExternalRefRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    @ColumnInfo(name = "external_id") val externalId: String
)

internal data class V4WatchedEpisodeExportRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    val source: MediaSource,
    @ColumnInfo(name = "external_id") val externalId: String,
    @ColumnInfo(name = "season_number") val seasonNumber: Int,
    @ColumnInfo(name = "episode_number") val episodeNumber: Int,
    @ColumnInfo(name = "watched_at") val watchedAt: Instant
)

internal data class PersonalStateFingerprintRow(
    @ColumnInfo(name = "library_count") val libraryCount: Int,
    @ColumnInfo(name = "library_id_sum") val libraryIdSum: Long,
    @ColumnInfo(name = "library_max_added_at") val libraryMaxAddedAt: String?,
    @ColumnInfo(name = "favorite_count") val favoriteCount: Int,
    @ColumnInfo(name = "favorite_id_sum") val favoriteIdSum: Long,
    @ColumnInfo(name = "favorite_max_added_at") val favoriteMaxAddedAt: String?,
    @ColumnInfo(name = "rating_count") val ratingCount: Int,
    @ColumnInfo(name = "rating_value_sum") val ratingValueSum: Long,
    @ColumnInfo(name = "rating_max_updated_at") val ratingMaxUpdatedAt: String?,
    @ColumnInfo(name = "movie_progress_count") val movieProgressCount: Int,
    @ColumnInfo(name = "movie_max_watched_at") val movieMaxWatchedAt: String?,
    @ColumnInfo(name = "movie_max_watched_date") val movieMaxWatchedDate: String?,
    @ColumnInfo(name = "series_progress_count") val seriesProgressCount: Int,
    @ColumnInfo(name = "series_max_completed_at") val seriesMaxCompletedAt: String?,
    @ColumnInfo(name = "series_max_watched_date") val seriesMaxWatchedDate: String?,
    @ColumnInfo(name = "abandoned_count") val abandonedCount: Int,
    @ColumnInfo(name = "abandoned_id_sum") val abandonedIdSum: Long,
    @ColumnInfo(name = "episode_progress_count") val episodeProgressCount: Int,
    @ColumnInfo(name = "episode_id_sum") val episodeIdSum: Long,
    @ColumnInfo(name = "episode_max_watched_at") val episodeMaxWatchedAt: String?
)

internal data class PortableSnapshotRows(
    val media: List<MediaEntity>,
    val refs: List<ExternalRefEntity>,
    val genres: List<MediaGenreEntity>,
    val memberships: List<LibraryMembershipEntity>,
    val seasons: List<SeasonEntity>,
    val episodes: List<EpisodeEntity>,
    val episodeProgress: List<EpisodeWatchProgressEntity>,
    val movieProgress: List<MovieWatchProgressEntity>,
    val seriesProgress: List<SeriesWatchProgressEntity>,
    val seriesStateOverrides: List<SeriesStateOverrideEntity>,
    val ratings: List<MediaRatingEntity>,
    val preferences: PortablePreferencesEntity?
)

@Dao
internal abstract class PortableSnapshotDao {
    @Query(
        "SELECT * FROM media_genres WHERE :includeCache OR local_media_id IN ($PORTABLE_MEDIA_IDS) ORDER BY local_media_id, genre_order"
    )
    protected abstract suspend fun getGenres(includeCache: Boolean): List<MediaGenreEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertGenres(genres: List<MediaGenreEntity>)

    @Query(
        "SELECT * FROM media_entries WHERE :includeCache OR local_media_id IN ($PORTABLE_MEDIA_IDS) ORDER BY local_media_id"
    )
    protected abstract suspend fun getMedia(includeCache: Boolean): List<MediaEntity>

    @Query(
        "SELECT * FROM external_refs WHERE :includeCache OR local_media_id IN ($PORTABLE_MEDIA_IDS) ORDER BY source, external_id"
    )
    protected abstract suspend fun getRefs(includeCache: Boolean): List<ExternalRefEntity>

    @Query("SELECT * FROM library_entries ORDER BY local_media_id")
    protected abstract suspend fun getMemberships(): List<LibraryMembershipEntity>

    @Query(
        "SELECT * FROM seasons WHERE :includeCache OR local_media_id IN ($PORTABLE_MEDIA_IDS) ORDER BY local_season_id"
    )
    protected abstract suspend fun getSeasons(includeCache: Boolean): List<SeasonEntity>

    @Query(
        """
        SELECT * FROM episodes WHERE :includeCache OR local_season_id IN (
            SELECT local_season_id FROM seasons WHERE local_media_id IN ($PORTABLE_MEDIA_IDS)
        ) ORDER BY local_episode_id
    """
    )
    protected abstract suspend fun getEpisodes(includeCache: Boolean): List<EpisodeEntity>

    @Query("SELECT * FROM episode_watch_progress ORDER BY local_episode_id")
    protected abstract suspend fun getEpisodeProgress(): List<EpisodeWatchProgressEntity>

    @Query("SELECT * FROM movie_watch_progress ORDER BY local_media_id")
    protected abstract suspend fun getMovieProgress(): List<MovieWatchProgressEntity>

    @Query("SELECT * FROM series_watch_progress ORDER BY local_media_id")
    protected abstract suspend fun getSeriesProgress(): List<SeriesWatchProgressEntity>

    @Query("SELECT * FROM series_state_overrides ORDER BY local_media_id")
    protected abstract suspend fun getSeriesStateOverrides(): List<SeriesStateOverrideEntity>

    @Query("SELECT * FROM media_ratings ORDER BY local_media_id")
    protected abstract suspend fun getRatings(): List<MediaRatingEntity>

    @Query("SELECT * FROM portable_preferences WHERE singleton_key = 1 LIMIT 1")
    abstract suspend fun getPreferences(): PortablePreferencesEntity?

    @Query("SELECT * FROM portable_preferences WHERE singleton_key = 1 LIMIT 1")
    abstract fun observePreferences(): Flow<PortablePreferencesEntity?>

    @Query("SELECT COUNT(*) FROM library_entries")
    abstract suspend fun countLibraryEntries(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMedia(media: MediaEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMediaBatch(media: List<MediaEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertExternalRef(ref: ExternalRefEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertExternalRefs(refs: List<ExternalRefEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMembership(membership: LibraryMembershipEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMemberships(memberships: List<LibraryMembershipEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeason(season: SeasonEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeasons(seasons: List<SeasonEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEpisode(episode: EpisodeEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEpisodes(episodes: List<EpisodeEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEpisodeProgress(progress: EpisodeWatchProgressEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEpisodeProgressBatch(progress: List<EpisodeWatchProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMovieProgress(progress: MovieWatchProgressEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertMovieProgressBatch(progress: List<MovieWatchProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeriesProgress(progress: SeriesWatchProgressEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeriesProgressBatch(progress: List<SeriesWatchProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeriesStateOverride(override: SeriesStateOverrideEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSeriesStateOverrides(overrides: List<SeriesStateOverrideEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertRating(rating: MediaRatingEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertRatings(ratings: List<MediaRatingEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun replacePreferences(preferences: PortablePreferencesEntity)

    @Query(
        """
        SELECT
            (SELECT COUNT(*) FROM library_entries) AS library_count,
            COALESCE((SELECT SUM(local_media_id) FROM library_entries), 0) AS library_id_sum,
            (SELECT MAX(added_at) FROM library_entries) AS library_max_added_at,
            (SELECT COUNT(*) FROM media_entries WHERE is_favorite = 1) AS favorite_count,
            COALESCE((SELECT SUM(local_media_id) FROM media_entries WHERE is_favorite = 1), 0) AS favorite_id_sum,
            (SELECT MAX(favorite_added_at) FROM media_entries WHERE is_favorite = 1) AS favorite_max_added_at,
            (SELECT COUNT(*) FROM media_ratings) AS rating_count,
            COALESCE((SELECT SUM(rating_value) FROM media_ratings), 0) AS rating_value_sum,
            (SELECT MAX(updated_at) FROM media_ratings) AS rating_max_updated_at,
            (SELECT COUNT(*) FROM movie_watch_progress) AS movie_progress_count,
            (SELECT MAX(watched_at) FROM movie_watch_progress) AS movie_max_watched_at,
            (SELECT MAX(watched_date) FROM movie_watch_progress) AS movie_max_watched_date,
            (SELECT COUNT(*) FROM series_watch_progress) AS series_progress_count,
            (SELECT MAX(completed_at) FROM series_watch_progress) AS series_max_completed_at,
            (SELECT MAX(watched_date) FROM series_watch_progress) AS series_max_watched_date,
            (SELECT COUNT(*) FROM series_state_overrides WHERE is_abandoned = 1) AS abandoned_count,
            COALESCE((SELECT SUM(local_media_id) FROM series_state_overrides WHERE is_abandoned = 1), 0) AS abandoned_id_sum,
            (SELECT COUNT(*) FROM episode_watch_progress) AS episode_progress_count,
            COALESCE((SELECT SUM(local_episode_id) FROM episode_watch_progress), 0) AS episode_id_sum,
            (SELECT MAX(watched_at) FROM episode_watch_progress) AS episode_max_watched_at
        """
    )
    abstract suspend fun readPersonalStateFingerprint(): PersonalStateFingerprintRow

    @Query("DELETE FROM notification_deliveries")
    abstract suspend fun deleteNotificationDeliveries()

    @Query("DELETE FROM release_events")
    abstract suspend fun deleteReleaseEvents()

    @Query("DELETE FROM episode_watch_progress")
    abstract suspend fun deleteEpisodeProgress()

    @Query("DELETE FROM movie_watch_progress")
    abstract suspend fun deleteMovieProgress()

    @Query("DELETE FROM series_watch_progress")
    abstract suspend fun deleteSeriesProgress()

    @Query("DELETE FROM series_state_overrides")
    abstract suspend fun deleteSeriesStateOverrides()

    @Query("DELETE FROM media_ratings")
    abstract suspend fun deleteRatings()

    @Query("DELETE FROM library_entries")
    abstract suspend fun deleteMemberships()

    @Query("DELETE FROM episodes")
    abstract suspend fun deleteEpisodes()

    @Query("DELETE FROM seasons")
    abstract suspend fun deleteSeasons()

    @Query("DELETE FROM media_genres")
    abstract suspend fun deleteGenres()

    @Query("DELETE FROM media_details")
    abstract suspend fun deleteDetails()

    @Query("DELETE FROM import_provenance_refs")
    abstract suspend fun deleteImportProvenanceRefs()

    @Query("DELETE FROM background_refresh_attempts")
    abstract suspend fun deleteBackgroundRefreshAttempts()

    @Query("DELETE FROM external_refs")
    abstract suspend fun deleteRefs()

    @Query("DELETE FROM media_entries")
    abstract suspend fun deleteMedia()

    @Query("DELETE FROM calendar_refresh_state")
    abstract suspend fun deleteCalendarRefreshState()

    @Query("DELETE FROM portable_preferences")
    abstract suspend fun deletePreferences()

    @Query(
        """
        SELECT
            m.local_media_id,
            m.title,
            COALESCE(
                m.release_year,
                CASE
                    WHEN m.release_date IS NOT NULL
                         AND length(m.release_date) >= 4
                         AND substr(m.release_date, 1, 4) GLOB '[0-9][0-9][0-9][0-9]'
                         AND CAST(substr(m.release_date, 1, 4) AS INTEGER) > 0
                    THEN CAST(substr(m.release_date, 1, 4) AS INTEGER)
                    ELSE NULL
                END
            ) AS release_year,
            m.is_favorite,
            m.favorite_added_at,
            l.added_at AS library_added_at,
            mp.watched_at AS movie_watched_at,
            mp.watched_date AS movie_watched_date,
            r.rating_value,
            r.rated_at,
            r.updated_at AS rating_updated_at
        FROM media_entries m
        LEFT JOIN library_entries l ON l.local_media_id = m.local_media_id
        LEFT JOIN movie_watch_progress mp ON mp.local_media_id = m.local_media_id
        LEFT JOIN media_ratings r ON r.local_media_id = m.local_media_id
        WHERE m.media_type = 'MOVIE'
          AND m.local_media_id > :afterLocalMediaId
          AND (
              m.is_favorite = 1
              OR l.local_media_id IS NOT NULL
              OR mp.local_media_id IS NOT NULL
              OR r.local_media_id IS NOT NULL
          )
        ORDER BY m.local_media_id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun getV4MovieBatch(afterLocalMediaId: Long, limit: Int): List<V4MovieExportRow>

    @Query(
        """
        SELECT
            m.local_media_id,
            m.title,
            COALESCE(
                m.release_year,
                CASE
                    WHEN m.release_date IS NOT NULL
                         AND length(m.release_date) >= 4
                         AND substr(m.release_date, 1, 4) GLOB '[0-9][0-9][0-9][0-9]'
                         AND CAST(substr(m.release_date, 1, 4) AS INTEGER) > 0
                    THEN CAST(substr(m.release_date, 1, 4) AS INTEGER)
                    ELSE NULL
                END
            ) AS release_year,
            m.is_favorite,
            m.favorite_added_at,
            l.added_at AS library_added_at,
            sp.completed_at AS series_completed_at,
            sp.watched_date AS series_watched_date,
            COALESCE(sso.is_abandoned, 0) AS is_abandoned,
            r.rating_value,
            r.rated_at,
            r.updated_at AS rating_updated_at
        FROM media_entries m
        LEFT JOIN library_entries l ON l.local_media_id = m.local_media_id
        LEFT JOIN series_watch_progress sp ON sp.local_media_id = m.local_media_id
        LEFT JOIN series_state_overrides sso ON sso.local_media_id = m.local_media_id
        LEFT JOIN media_ratings r ON r.local_media_id = m.local_media_id
        WHERE m.media_type = 'SERIES'
          AND m.local_media_id > :afterLocalMediaId
          AND (
              m.is_favorite = 1
              OR l.local_media_id IS NOT NULL
              OR sp.local_media_id IS NOT NULL
              OR COALESCE(sso.is_abandoned, 0) = 1
              OR r.local_media_id IS NOT NULL
              OR EXISTS (
                  SELECT 1
                  FROM seasons s
                  INNER JOIN episodes e ON e.local_season_id = s.local_season_id
                  INNER JOIN episode_watch_progress ewp ON ewp.local_episode_id = e.local_episode_id
                  WHERE s.local_media_id = m.local_media_id
              )
          )
        ORDER BY m.local_media_id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun getV4SeriesBatch(afterLocalMediaId: Long, limit: Int): List<V4SeriesExportRow>

    @Query(
        """
        SELECT local_media_id, external_id
        FROM external_refs
        WHERE source = 'TMDB'
          AND media_type = :mediaType
          AND local_media_id IN (:localMediaIds)
        ORDER BY local_media_id ASC, is_alias ASC, length(external_id), external_id ASC
        """
    )
    abstract suspend fun getV4TmdbExternalRefs(mediaType: MediaType, localMediaIds: List<Long>): List<V4ExternalRefRow>

    @Query(
        """
        SELECT
            s.local_media_id,
            e.source,
            e.external_id,
            s.season_number,
            e.episode_number,
            ewp.watched_at
        FROM seasons s
        INNER JOIN episodes e ON e.local_season_id = s.local_season_id
        INNER JOIN episode_watch_progress ewp ON ewp.local_episode_id = e.local_episode_id
        WHERE s.local_media_id IN (:seriesIds)
          AND (
              s.local_media_id > :afterMediaId
              OR (s.local_media_id = :afterMediaId AND s.season_number > :afterSeasonNumber)
              OR (
                  s.local_media_id = :afterMediaId
                  AND s.season_number = :afterSeasonNumber
                  AND e.episode_number > :afterEpisodeNumber
              )
          )
        ORDER BY s.local_media_id ASC, s.season_number ASC, e.episode_number ASC
        LIMIT :limit
        """
    )
    abstract suspend fun getV4WatchedEpisodesBatch(
        seriesIds: List<Long>,
        afterMediaId: Long,
        afterSeasonNumber: Int,
        afterEpisodeNumber: Int,
        limit: Int
    ): List<V4WatchedEpisodeExportRow>

    @Transaction
    open suspend fun readSnapshot(includeCache: Boolean = true): PortableSnapshotRows = PortableSnapshotRows(
        media = getMedia(includeCache), refs = getRefs(includeCache), memberships = getMemberships(),
        genres = getGenres(includeCache),
        seasons = getSeasons(includeCache),
        episodes = getEpisodes(includeCache), episodeProgress = getEpisodeProgress(),
        movieProgress = getMovieProgress(), seriesProgress = getSeriesProgress(),
        seriesStateOverrides = getSeriesStateOverrides(),
        ratings = getRatings(),
        preferences = getPreferences()
    )
}
