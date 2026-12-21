package com.cydoniancitizen.bingee.data.importexport

import androidx.room.withTransaction
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.EpisodeEntity
import com.cydoniancitizen.bingee.data.library.local.EpisodeWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.ExternalRefEntity
import com.cydoniancitizen.bingee.data.library.local.LibraryMembershipEntity
import com.cydoniancitizen.bingee.data.library.local.MediaEntity
import com.cydoniancitizen.bingee.data.library.local.MediaGenreEntity
import com.cydoniancitizen.bingee.data.library.local.MediaRatingEntity
import com.cydoniancitizen.bingee.data.library.local.MovieWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.PersonalStateFingerprintRow
import com.cydoniancitizen.bingee.data.library.local.PortableSnapshotDao
import com.cydoniancitizen.bingee.data.library.local.ReleaseEventDao
import com.cydoniancitizen.bingee.data.library.local.SeasonEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesStateOverrideEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.V4WatchedEpisodeExportRow
import com.cydoniancitizen.bingee.data.settings.AppLanguage
import com.cydoniancitizen.bingee.data.settings.AppTheme
import com.cydoniancitizen.bingee.data.settings.DataStoreReleaseNotificationPreferences
import com.cydoniancitizen.bingee.data.settings.PortableUserPreferencesStore
import com.cydoniancitizen.bingee.data.settings.ProfileDisplayModes
import com.cydoniancitizen.bingee.data.settings.ProfileViewMode
import com.cydoniancitizen.bingee.data.tmdb.TmdbImageUrlResolver
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class RestoreStage {
    DELETE_EXISTING,
    MEDIA,
    EXTERNAL_REFERENCES,
    GENRES,
    SEASONS,
    EPISODES,
    LIBRARY_MEMBERSHIP,
    MOVIE_PROGRESS,
    SERIES_PROGRESS,
    SERIES_STATE,
    EPISODE_PROGRESS,
    RATINGS,
    RELEASE_EVENTS
}

internal fun interface RestoreFailureInjector {
    fun check(stage: RestoreStage)
}

internal data class LocalPersonalStateSnapshot(
    val restoreIdentity: RestoreIdentity,
    val personalMutationVersion: Long,
    val fingerprint: PersonalStateFingerprintRow
)

internal class BackupRestoreFailure(val kind: BackupFailureKind, cause: Throwable? = null) :
    RuntimeException(kind.name, cause)

private val backupRefOrdering = compareBy<BackupRef>(
    { it.source.name },
    { it.canonicalIdForOrdering() }
)

private fun BackupRef.canonicalIdForOrdering(): String =
    if (externalId.firstOrNull() != '0') externalId else canonicalTmdbIdOrNull() ?: externalId

@Singleton
internal class BackupDataStore @Inject constructor(
    private val database: BingeeDatabase,
    private val snapshotDao: PortableSnapshotDao,
    private val releaseEventDao: ReleaseEventDao,
    private val notificationPreferences: DataStoreReleaseNotificationPreferences,
    private val portableUserPreferences: PortableUserPreferencesStore,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) {
    suspend fun readPortableData(): BackupData {
        notificationPreferences.preferences.first()
        portableUserPreferences.ensureLegacyBridge()
        return database.withTransaction {
            val rows = snapshotDao.readSnapshot(includeCache = false)
            val seasonById = rows.seasons.associateBy { it.localSeasonId }
            val watchedEpisodeIds = rows.episodeProgress.map { it.localEpisodeId }.toSet()
            val episodeMediaIds = rows.episodes
                .filter { it.localEpisodeId in watchedEpisodeIds }
                .mapNotNull { episode -> seasonById[episode.localSeasonId]?.localMediaId }
                .toSet()

            val portableMediaIds = buildSet {
                addAll(rows.memberships.map { it.localMediaId })
                addAll(rows.ratings.map { it.localMediaId })
                addAll(rows.movieProgress.map { it.localMediaId })
                addAll(rows.seriesProgress.map { it.localMediaId })
                addAll(rows.seriesStateOverrides.map { it.localMediaId })
                addAll(episodeMediaIds)
                addAll(rows.media.filter { it.isFavorite }.map { it.localMediaId })
            }
            val media = rows.media.filter { it.localMediaId in portableMediaIds }
            val refsByMedia = rows.refs.groupBy { it.localMediaId }
            val genresByMedia = rows.genres.groupBy { it.localMediaId }
            val typeByMedia = media.associate { it.localMediaId to it.mediaType }
            val primaryByMedia = media.associate { entity ->
                entity.localMediaId to refsByMedia.getValue(entity.localMediaId)
                    .filterNot { it.isAlias }
                    .map { BackupRef(it.source, it.externalId) }
                    .sortedWith(backupRefOrdering)
                    .first()
            }
            val mediaRecords = media.map { entity ->
                BackupMedia(
                    primaryRef = primaryByMedia.getValue(entity.localMediaId),
                    externalRefs = refsByMedia.getValue(entity.localMediaId)
                        .map { BackupRef(it.source, it.externalId) }
                        .sortedWith(backupRefOrdering),
                    mediaType = entity.mediaType,
                    title = entity.title,
                    originalTitle = entity.originalTitle,
                    overview = entity.overview,
                    posterUrl = entity.posterUrl,
                    releaseDate = entity.releaseDate,
                    isFavorite = entity.isFavorite,
                    favoriteAddedAt = entity.favoriteAddedAt,
                    genres = genresByMedia[entity.localMediaId].orEmpty()
                        .map { BackupGenre(it.name, it.source, it.genreId) },
                    runtimeMinutes = entity.runtimeMinutes.takeIf { entity.mediaType == MediaType.MOVIE }
                )
            }.sortedWith(
                compareBy<BackupMedia, BackupRef>(backupRefOrdering) { it.primaryRef }
                    .thenBy { it.mediaType.name }
            )

            val selectedSeries = media.filter { it.mediaType == MediaType.SERIES }.map { it.localMediaId }.toSet()
            val seasons = rows.seasons.filter { it.localMediaId in selectedSeries }
            val seasonParentRefs = seasons.associate { it.localSeasonId to primaryByMedia.getValue(it.localMediaId) }
            val seasonRecords = seasons.map { season ->
                val externalId = season.externalId ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
                BackupSeason(
                    mediaRef = seasonParentRefs.getValue(season.localSeasonId),
                    externalRef = BackupRef(season.source, externalId),
                    seasonNumber = season.seasonNumber,
                    name = season.name,
                    overview = season.overview,
                    posterUrl = season.posterUrl,
                    airDate = season.airDate,
                    episodeCount = season.episodeCount,
                    isKnownEmpty = season.isKnownEmpty
                )
            }.sortedWith(
                compareBy<BackupSeason, BackupRef>(backupRefOrdering) { it.mediaRef }
                    .thenBy { it.seasonNumber }
                    .thenBy(backupRefOrdering) { it.externalRef }
            )

            val seasonRefs = seasons.associate {
                it.localSeasonId to BackupRef(
                    it.source,
                    it.externalId ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
                )
            }
            val seasonIds = seasons.map { it.localSeasonId }.toSet()
            val episodes = rows.episodes.filter { it.localSeasonId in seasonIds }
            val episodeRecords = episodes.map { episode ->
                BackupEpisode(
                    seasonRef = seasonRefs.getValue(episode.localSeasonId),
                    externalRef = BackupRef(episode.source, episode.externalId),
                    episodeNumber = episode.episodeNumber,
                    title = episode.title ?: throw BackupExportFailure(BackupFailureKind.VALIDATION),
                    overview = episode.overview,
                    airDate = episode.airDate,
                    runtimeMinutes = episode.runtimeMinutes,
                    stillUrl = episode.stillUrl
                )
            }.sortedWith(
                compareBy<BackupEpisode, BackupRef>(backupRefOrdering) { it.seasonRef }
                    .thenBy { it.episodeNumber }
                    .thenBy(backupRefOrdering) { it.externalRef }
            )

            val episodeRefById = rows.episodes.associate { it.localEpisodeId to BackupRef(it.source, it.externalId) }
            val dataPreferences = rows.preferences?.let {
                BackupPreferences(
                    it.notificationLeadDays,
                    it.notifyMovieReleases,
                    it.notifySeasonPremieres,
                    it.notifyEpisodeAirings,
                    theme = parseTheme(it.theme),
                    language = AppLanguage.fromPreferenceValue(it.language),
                    hideEpisodeSpoilers = it.hideEpisodeSpoilers,
                    profileDisplayModes = ProfileDisplayModes(
                        watchedMovies = parseProfileViewMode(it.watchedMoviesDisplayMode),
                        watchedTvSeries = parseProfileViewMode(it.watchedTvSeriesDisplayMode),
                        watchLaterMovies = parseProfileViewMode(it.watchLaterMoviesDisplayMode),
                        watchLaterTvSeries = parseProfileViewMode(it.watchLaterTvSeriesDisplayMode),
                        favoritesMovies = parseProfileViewMode(it.favoritesMoviesDisplayMode),
                        favoritesTvSeries = parseProfileViewMode(it.favoritesTvSeriesDisplayMode)
                    )
                )
            } ?: BackupPreferences(1, true, true, true)
            BackupData(
                media = mediaRecords,
                seasons = seasonRecords,
                episodes = episodeRecords,
                library = rows.memberships.filter { it.localMediaId in portableMediaIds }
                    .map {
                        BackupLibraryEntry(
                            primaryByMedia.getValue(it.localMediaId),
                            it.addedAt,
                            typeByMedia.getValue(it.localMediaId)
                        )
                    }
                    .sortedWith(
                        compareBy<BackupLibraryEntry, BackupRef>(backupRefOrdering) { it.mediaRef }
                            .thenBy { it.mediaType?.name.orEmpty() }
                    ),
                movieProgress = rows.movieProgress.filter { it.localMediaId in portableMediaIds }
                    .map { BackupMovieProgress(primaryByMedia.getValue(it.localMediaId), it.watchedAt, it.watchedDate) }
                    .sortedWith(
                        compareBy<BackupMovieProgress, BackupRef>(backupRefOrdering) { it.mediaRef }
                    ),
                seriesProgress = rows.seriesProgress.filter { it.localMediaId in portableMediaIds }
                    .map {
                        BackupSeriesProgress(primaryByMedia.getValue(it.localMediaId), it.completedAt, it.watchedDate)
                    }
                    .sortedWith(
                        compareBy<BackupSeriesProgress, BackupRef>(backupRefOrdering) { it.mediaRef }
                    ),
                abandonedSeries = rows.seriesStateOverrides
                    .filter { it.isAbandoned && it.localMediaId in portableMediaIds }
                    .map { BackupAbandonedSeries(primaryByMedia.getValue(it.localMediaId)) }
                    .sortedWith(
                        compareBy<BackupAbandonedSeries, BackupRef>(backupRefOrdering) { it.mediaRef }
                    ),
                episodeProgress = rows.episodeProgress.filter { it.localEpisodeId in episodeRefById }
                    .map { BackupEpisodeProgress(episodeRefById.getValue(it.localEpisodeId), it.watchedAt) }
                    .sortedWith(
                        compareBy<BackupEpisodeProgress, BackupRef>(backupRefOrdering) { it.episodeRef }
                    ),
                ratings = rows.ratings.filter { it.localMediaId in portableMediaIds }
                    .map {
                        BackupRating(
                            primaryByMedia.getValue(it.localMediaId),
                            it.ratingValue,
                            it.ratedAt,
                            it.updatedAt,
                            typeByMedia.getValue(it.localMediaId)
                        )
                    }
                    .sortedWith(
                        compareBy<BackupRating, BackupRef>(backupRefOrdering) { it.mediaRef }
                            .thenBy { it.mediaType?.name.orEmpty() }
                    ),
                preferences = dataPreferences
            )
        }
    }

    suspend fun currentLibraryCount(): Int = snapshotDao.countLibraryEntries()

    fun observeMetadataBackfillStatus() = database.libraryDao().observeMetadataBackfillStatus()

    /**
     * Captures a coherent snapshot of local personal state and restore generation at preview time
     * so concurrent personal mutations or restores between preview and confirmation are rejected.
     */
    suspend fun capturePersonalStateSnapshot(): LocalPersonalStateSnapshot = database.withTransaction {
        LocalPersonalStateSnapshot(
            restoreIdentity = restoreGeneration.currentIdentity,
            personalMutationVersion = restoreGeneration.personalMutationVersion,
            fingerprint = snapshotDao.readPersonalStateFingerprint()
        )
    }

    /**
     * Restores a validated legacy v1/v2/v3 backup inside a single Room transaction while preserving
     * existing application settings (`portable_preferences`, DataStore, TMDB credentials).
     */
    suspend fun restore(
        plan: ValidatedBackupPlan,
        failureInjector: RestoreFailureInjector = RestoreFailureInjector {},
        expectedLocalState: LocalPersonalStateSnapshot? = null,
        stagedFile: StagedBackupFile? = null
    ) {
        if (stagedFile != null && !stagedFile.verifyIntegrity()) {
            throw BackupRestoreFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
        runAtomicRestore(expectedLocalState) {
            val data = plan.document.data
            val exportedAt = plan.document.exportedAt
            deleteReplaceableTables()
            failureInjector.check(RestoreStage.DELETE_EXISTING)

            val mediaIds = linkedMapOf<String, Long>()
            data.media.forEach { media ->
                currentCoroutineContext().ensureActive()
                val localId = snapshotDao.insertMedia(
                    MediaEntity(
                        mediaType = media.mediaType,
                        title = media.title,
                        originalTitle = media.originalTitle,
                        overview = media.overview,
                        posterUrl = TmdbImageUrlResolver.canonicalUrlOrNull(media.posterUrl),
                        releaseDate = media.releaseDate,
                        createdAt = exportedAt,
                        metadataUpdatedAt = exportedAt,
                        isFavorite = media.isFavorite,
                        favoriteAddedAt = media.favoriteAddedAt,
                        runtimeMinutes = media.runtimeMinutes
                    )
                )
                mediaIds[media.primaryRef.key(media.mediaType)] = localId
            }
            failureInjector.check(RestoreStage.MEDIA)

            val externalRefs = ArrayList<ExternalRefEntity>(BATCH_INSERT_SIZE)
            data.media.forEach { media ->
                val localId = checkNotNull(mediaIds[media.primaryRef.key(media.mediaType)])
                media.externalRefs.forEach { ref ->
                    mediaIds[ref.key(media.mediaType)] = localId
                    externalRefs.add(
                        ExternalRefEntity(
                            localId,
                            ref.source,
                            media.mediaType,
                            ref.externalId,
                            isAlias =
                            ref.key() != media.primaryRef.key()
                        )
                    )
                    if (externalRefs.size >= BATCH_INSERT_SIZE) {
                        snapshotDao.insertExternalRefs(externalRefs)
                        externalRefs.clear()
                    }
                }
            }
            if (externalRefs.isNotEmpty()) snapshotDao.insertExternalRefs(externalRefs)
            failureInjector.check(RestoreStage.EXTERNAL_REFERENCES)

            data.media.forEach { media ->
                if (media.genres.isNotEmpty()) {
                    val localId = checkNotNull(mediaIds[media.primaryRef.key(media.mediaType)])
                    snapshotDao.insertGenres(
                        media.genres.mapIndexed { order, genre ->
                            MediaGenreEntity(localId, order, genre.name, genre.source, genre.genreId)
                        }
                    )
                }
            }
            failureInjector.check(RestoreStage.GENRES)

            val seasonIds = linkedMapOf<String, Long>()
            data.seasons.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                currentCoroutineContext().ensureActive()
                val inserted = snapshotDao.insertSeasons(
                    chunk.map { season ->
                        SeasonEntity(
                            localMediaId = checkNotNull(mediaIds[season.mediaRef.key(MediaType.SERIES)]),
                            source = season.externalRef.source,
                            externalId = season.externalRef.externalId,
                            seasonNumber = season.seasonNumber,
                            name = season.name,
                            overview = season.overview,
                            posterUrl = TmdbImageUrlResolver.canonicalUrlOrNull(season.posterUrl),
                            airDate = season.airDate,
                            episodeCount = season.episodeCount,
                            metadataUpdatedAt = exportedAt,
                            episodesFetchedAt = null,
                            isKnownEmpty = season.isKnownEmpty
                        )
                    }
                )
                for (i in chunk.indices) {
                    seasonIds[chunk[i].externalRef.key()] = inserted[i]
                }
            }
            failureInjector.check(RestoreStage.SEASONS)

            val episodeIds = linkedMapOf<String, Long>()
            data.episodes.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                currentCoroutineContext().ensureActive()
                val inserted = snapshotDao.insertEpisodes(
                    chunk.map { episode ->
                        EpisodeEntity(
                            localSeasonId = checkNotNull(seasonIds[episode.seasonRef.key()]),
                            source = episode.externalRef.source,
                            externalId = episode.externalRef.externalId,
                            episodeNumber = episode.episodeNumber,
                            title = episode.title,
                            overview = episode.overview,
                            airDate = episode.airDate,
                            runtimeMinutes = episode.runtimeMinutes,
                            stillUrl = TmdbImageUrlResolver.canonicalUrlOrNull(episode.stillUrl),
                            metadataUpdatedAt = exportedAt
                        )
                    }
                )
                for (i in chunk.indices) {
                    episodeIds[chunk[i].externalRef.key()] = inserted[i]
                }
            }
            failureInjector.check(RestoreStage.EPISODES)

            data.library.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                snapshotDao.insertMemberships(
                    chunk.map { entry ->
                        LibraryMembershipEntity(mediaIds.resolve(entry.mediaRef, entry.mediaType), entry.addedAt)
                    }
                )
            }
            failureInjector.check(RestoreStage.LIBRARY_MEMBERSHIP)

            data.abandonedSeries.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                snapshotDao.insertSeriesStateOverrides(
                    chunk.map { abandoned ->
                        SeriesStateOverrideEntity(checkNotNull(mediaIds[abandoned.mediaRef.key(MediaType.SERIES)]))
                    }
                )
            }
            failureInjector.check(RestoreStage.SERIES_STATE)

            data.movieProgress.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                snapshotDao.insertMovieProgressBatch(
                    chunk.map { progress ->
                        MovieWatchProgressEntity(
                            localMediaId = checkNotNull(mediaIds[progress.mediaRef.key(MediaType.MOVIE)]),
                            watchedAt = progress.watchedAt,
                            watchedDate = progress.watchedDate
                        )
                    }
                )
            }
            failureInjector.check(RestoreStage.MOVIE_PROGRESS)

            data.seriesProgress.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                snapshotDao.insertSeriesProgressBatch(
                    chunk.map { progress ->
                        SeriesWatchProgressEntity(
                            localMediaId = checkNotNull(mediaIds[progress.mediaRef.key(MediaType.SERIES)]),
                            watchedDate = progress.watchedDate,
                            completedAt = progress.completedAt
                        )
                    }
                )
            }
            failureInjector.check(RestoreStage.SERIES_PROGRESS)

            data.episodeProgress.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                currentCoroutineContext().ensureActive()
                snapshotDao.insertEpisodeProgressBatch(
                    chunk.map { progress ->
                        EpisodeWatchProgressEntity(
                            checkNotNull(episodeIds[progress.episodeRef.key()]),
                            progress.watchedAt
                        )
                    }
                )
            }
            failureInjector.check(RestoreStage.EPISODE_PROGRESS)

            data.ratings.chunked(BATCH_INSERT_SIZE).forEach { chunk ->
                snapshotDao.insertRatings(
                    chunk.map { rating ->
                        MediaRatingEntity(
                            mediaIds.resolve(rating.mediaRef, rating.mediaType),
                            rating.rating,
                            rating.ratedAt,
                            rating.updatedAt
                        )
                    }
                )
            }
            failureInjector.check(RestoreStage.RATINGS)

            releaseEventDao.backfill(exportedAt)
            failureInjector.check(RestoreStage.RELEASE_EVENTS)
        }
    }

    /**
     * Atomically restores a validated Backup JSON v4 [stagedFile] inside a single Room transaction
     * using two bounded-memory streaming passes (Pass A: movies & series headers; Pass B: watched
     * episodes) with SHA-256 verification on every pass, batch inserts, stub seasons/episodes for
     * missing TMDB metadata, zero artificial dates/events, and zero changes to app settings.
     */
    suspend fun restoreV4(
        stagedFile: StagedBackupFile,
        preview: BackupV4Preview,
        expectedLocalState: LocalPersonalStateSnapshot? = null,
        failureInjector: RestoreFailureInjector = RestoreFailureInjector {}
    ) = withContext(Dispatchers.IO) {
        if (!stagedFile.verifyIntegrity()) {
            throw BackupRestoreFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
        runAtomicRestore(expectedLocalState) {
            val exportedAt = preview.exportedAt
            deleteReplaceableTables()
            failureInjector.check(RestoreStage.DELETE_EXISTING)

            val seriesLocalIds = LongArray(preview.seriesCount)
            val movieBatch = ArrayList<BackupV4Movie>(BATCH_INSERT_SIZE)
            val seriesBatch = ArrayList<Pair<Int, BackupV4SeriesHeader>>(BATCH_INSERT_SIZE)
            val episodeBatch = ArrayList<Pair<Int, BackupV4WatchedEpisode>>(BATCH_INSERT_SIZE)
            val activeSeriesSeasons = HashMap<Long, Long>()
            var maxCompletedSeriesIndex = -1

            suspend fun flushMovies() {
                if (movieBatch.isEmpty()) return
                val insertedIds = snapshotDao.insertMediaBatch(
                    movieBatch.map { movie ->
                        MediaEntity(
                            mediaType = MediaType.MOVIE,
                            title = movie.title,
                            originalTitle = null,
                            overview = null,
                            posterUrl = null,
                            releaseDate = null,
                            releaseYear = movie.year,
                            createdAt = exportedAt,
                            metadataUpdatedAt = exportedAt,
                            isFavorite = movie.favorite,
                            favoriteAddedAt = movie.favoriteAddedAt,
                            runtimeMinutes = null
                        )
                    }
                )
                failureInjector.check(RestoreStage.MEDIA)

                val refs = ArrayList<ExternalRefEntity>(movieBatch.size)
                val memberships = ArrayList<LibraryMembershipEntity>()
                val movieProgress = ArrayList<MovieWatchProgressEntity>()
                val ratings = ArrayList<MediaRatingEntity>()
                for (i in movieBatch.indices) {
                    val movie = movieBatch[i]
                    val localId = insertedIds[i]
                    refs.add(ExternalRefEntity(localId, MediaSource.TMDB, MediaType.MOVIE, movie.tmdbId.toString()))
                    for (alias in movie.tmdbAliases) {
                        refs.add(
                            ExternalRefEntity(
                                localId,
                                MediaSource.TMDB,
                                MediaType.MOVIE,
                                alias.toString(),
                                isAlias = true
                            )
                        )
                    }
                    movie.addedAt?.let { memberships.add(LibraryMembershipEntity(localId, it)) }
                    movie.watchedAt?.let {
                        movieProgress.add(MovieWatchProgressEntity(localId, it, movie.watchedDate))
                    }
                    movie.rating?.let { r ->
                        ratings.add(MediaRatingEntity(localId, r.value, r.ratedAt, r.updatedAt))
                    }
                }
                snapshotDao.insertExternalRefs(refs)
                failureInjector.check(RestoreStage.EXTERNAL_REFERENCES)
                if (memberships.isNotEmpty()) {
                    snapshotDao.insertMemberships(memberships)
                    failureInjector.check(RestoreStage.LIBRARY_MEMBERSHIP)
                }
                if (movieProgress.isNotEmpty()) {
                    snapshotDao.insertMovieProgressBatch(movieProgress)
                    failureInjector.check(RestoreStage.MOVIE_PROGRESS)
                }
                if (ratings.isNotEmpty()) {
                    snapshotDao.insertRatings(ratings)
                    failureInjector.check(RestoreStage.RATINGS)
                }
                movieBatch.clear()
            }

            suspend fun flushSeriesHeaders() {
                if (seriesBatch.isEmpty()) return
                val insertedIds = snapshotDao.insertMediaBatch(
                    seriesBatch.map { (_, series) ->
                        MediaEntity(
                            mediaType = MediaType.SERIES,
                            title = series.title,
                            originalTitle = null,
                            overview = null,
                            posterUrl = null,
                            releaseDate = null,
                            releaseYear = series.year,
                            createdAt = exportedAt,
                            metadataUpdatedAt = exportedAt,
                            isFavorite = series.favorite,
                            favoriteAddedAt = series.favoriteAddedAt,
                            runtimeMinutes = null
                        )
                    }
                )
                failureInjector.check(RestoreStage.MEDIA)

                val refs = ArrayList<ExternalRefEntity>(seriesBatch.size)
                val memberships = ArrayList<LibraryMembershipEntity>()
                val seriesProgress = ArrayList<SeriesWatchProgressEntity>()
                val overrides = ArrayList<SeriesStateOverrideEntity>()
                val ratings = ArrayList<MediaRatingEntity>()
                for (i in seriesBatch.indices) {
                    val (seriesIndex, series) = seriesBatch[i]
                    val localId = insertedIds[i]
                    seriesLocalIds[seriesIndex] = localId
                    refs.add(ExternalRefEntity(localId, MediaSource.TMDB, MediaType.SERIES, series.tmdbId.toString()))
                    for (alias in series.tmdbAliases) {
                        refs.add(
                            ExternalRefEntity(
                                localId,
                                MediaSource.TMDB,
                                MediaType.SERIES,
                                alias.toString(),
                                isAlias = true
                            )
                        )
                    }
                    series.addedAt?.let { memberships.add(LibraryMembershipEntity(localId, it)) }
                    series.completedAt?.let {
                        seriesProgress.add(SeriesWatchProgressEntity(localId, series.watchedDate, it))
                    }
                    if (series.abandoned) {
                        overrides.add(SeriesStateOverrideEntity(localId, isAbandoned = true))
                    }
                    series.rating?.let { r ->
                        ratings.add(MediaRatingEntity(localId, r.value, r.ratedAt, r.updatedAt))
                    }
                }
                snapshotDao.insertExternalRefs(refs)
                failureInjector.check(RestoreStage.EXTERNAL_REFERENCES)
                if (memberships.isNotEmpty()) {
                    snapshotDao.insertMemberships(memberships)
                    failureInjector.check(RestoreStage.LIBRARY_MEMBERSHIP)
                }
                if (seriesProgress.isNotEmpty()) {
                    snapshotDao.insertSeriesProgressBatch(seriesProgress)
                    failureInjector.check(RestoreStage.SERIES_PROGRESS)
                }
                if (overrides.isNotEmpty()) {
                    snapshotDao.insertSeriesStateOverrides(overrides)
                    failureInjector.check(RestoreStage.SERIES_STATE)
                }
                if (ratings.isNotEmpty()) {
                    snapshotDao.insertRatings(ratings)
                    failureInjector.check(RestoreStage.RATINGS)
                }
                seriesBatch.clear()
            }

            suspend fun flushEpisodesBatch() {
                if (episodeBatch.isEmpty()) {
                    if (maxCompletedSeriesIndex >= 0 && activeSeriesSeasons.isNotEmpty()) {
                        activeSeriesSeasons.entries.removeAll { (key, _) ->
                            (key ushr 32).toInt() <= maxCompletedSeriesIndex
                        }
                    }
                    return
                }
                val missingSeasonKeys = ArrayList<Long>()
                val missingSeasonEntities = ArrayList<SeasonEntity>()
                val seenMissing = HashSet<Long>()
                for ((seriesIndex, ep) in episodeBatch) {
                    val key = (seriesIndex.toLong() shl 32) or (ep.season.toLong() and 0xFFFF_FFFFL)
                    if (!activeSeriesSeasons.containsKey(key) && seenMissing.add(key)) {
                        missingSeasonKeys.add(key)
                        missingSeasonEntities.add(
                            SeasonEntity(
                                localMediaId = seriesLocalIds[seriesIndex],
                                source = MediaSource.TMDB,
                                externalId = null,
                                seasonNumber = ep.season,
                                name = null,
                                overview = null,
                                posterUrl = null,
                                airDate = null,
                                episodeCount = 0,
                                metadataUpdatedAt = exportedAt,
                                episodesFetchedAt = null,
                                episodesLanguage = null,
                                isKnownEmpty = false
                            )
                        )
                    }
                }
                if (missingSeasonEntities.isNotEmpty()) {
                    val insertedSeasonIds = snapshotDao.insertSeasons(missingSeasonEntities)
                    for (i in missingSeasonKeys.indices) {
                        activeSeriesSeasons[missingSeasonKeys[i]] = insertedSeasonIds[i]
                    }
                    failureInjector.check(RestoreStage.SEASONS)
                }

                val insertedEpisodeIds = snapshotDao.insertEpisodes(
                    episodeBatch.map { (seriesIndex, ep) ->
                        val key = (seriesIndex.toLong() shl 32) or (ep.season.toLong() and 0xFFFF_FFFFL)
                        EpisodeEntity(
                            localSeasonId = checkNotNull(activeSeriesSeasons[key]),
                            source = MediaSource.TMDB,
                            externalId = ep.tmdbId.toString(),
                            episodeNumber = ep.episode,
                            title = null,
                            overview = null,
                            airDate = null,
                            runtimeMinutes = null,
                            stillUrl = null,
                            metadataUpdatedAt = exportedAt
                        )
                    }
                )
                failureInjector.check(RestoreStage.EPISODES)

                val progressRows = ArrayList<EpisodeWatchProgressEntity>(episodeBatch.size)
                for (i in episodeBatch.indices) {
                    progressRows.add(
                        EpisodeWatchProgressEntity(insertedEpisodeIds[i], episodeBatch[i].second.watchedAt)
                    )
                }
                snapshotDao.insertEpisodeProgressBatch(progressRows)
                failureInjector.check(RestoreStage.EPISODE_PROGRESS)
                episodeBatch.clear()
                if (maxCompletedSeriesIndex >= 0 && activeSeriesSeasons.isNotEmpty()) {
                    activeSeriesSeasons.entries.removeAll { (key, _) ->
                        (key ushr 32).toInt() <= maxCompletedSeriesIndex
                    }
                }
            }

            BackupV4JsonDecoder.streamVerifiedForRestore(
                staged = stagedFile,
                expectedMovieCount = preview.movieCount,
                expectedSeriesCount = preview.seriesCount,
                expectedWatchedEpisodeCount = preview.watchedEpisodeCount,
                sink = object : BackupV4RestoreSink {
                    override suspend fun onMovie(movie: BackupV4Movie) {
                        movieBatch.add(movie)
                        if (movieBatch.size >= BATCH_INSERT_SIZE) flushMovies()
                    }

                    override suspend fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {
                        if (movieBatch.isNotEmpty()) flushMovies()
                        seriesBatch.add(seriesIndex to series)
                        if (seriesBatch.size >= BATCH_INSERT_SIZE) flushSeriesHeaders()
                    }

                    override suspend fun onHeadersComplete() {
                        flushMovies()
                        flushSeriesHeaders()
                    }

                    override suspend fun onWatchedEpisode(seriesIndex: Int, episode: BackupV4WatchedEpisode) {
                        episodeBatch.add(seriesIndex to episode)
                        if (episodeBatch.size >= BATCH_INSERT_SIZE) {
                            flushEpisodesBatch()
                        }
                    }

                    override suspend fun onSeriesEpisodesComplete(seriesIndex: Int) {
                        if (seriesIndex > maxCompletedSeriesIndex) {
                            maxCompletedSeriesIndex = seriesIndex
                        }
                    }

                    override suspend fun onAllEpisodesComplete() {
                        flushEpisodesBatch()
                        activeSeriesSeasons.clear()
                    }
                }
            )
            // v4 intentionally inserts zero release_events because restored titles have no full dates.
            failureInjector.check(RestoreStage.RELEASE_EVENTS)
        }
    }

    private suspend fun runAtomicRestore(
        expectedLocalState: LocalPersonalStateSnapshot?,
        applyInsideTransaction: suspend () -> Unit
    ) {
        restoreGeneration.restoreMutex.withLock {
            val beforeIdentity = restoreGeneration.currentIdentity
            restoreGeneration.beginRestore()
            var transactionBodyCompleted = false
            try {
                database.withTransaction {
                    if (expectedLocalState != null) {
                        val sameGeneration = expectedLocalState.restoreIdentity.activeRestores == 0 &&
                            expectedLocalState.restoreIdentity.generation == beforeIdentity.generation
                        val sameMutations =
                            expectedLocalState.personalMutationVersion == restoreGeneration.personalMutationVersion
                        val sameFingerprint =
                            snapshotDao.readPersonalStateFingerprint() == expectedLocalState.fingerprint
                        if (!sameGeneration || !sameMutations || !sameFingerprint) {
                            throw BackupRestoreFailure(BackupFailureKind.STALE_PREVIEW)
                        }
                    }
                    applyInsideTransaction()
                    transactionBodyCompleted = true
                }
            } catch (failure: Throwable) {
                if (transactionBodyCompleted) {
                    throw BackupRestoreFailure(BackupFailureKind.COMMIT_UNCERTAIN, failure)
                }
                when {
                    failure is CancellationException -> throw failure
                    failure is BackupRestoreFailure -> throw failure
                    failure is BackupParseFailure -> throw BackupRestoreFailure(failure.kind, failure)
                    failure.isInsufficientStorageError() ->
                        throw BackupRestoreFailure(BackupFailureKind.INSUFFICIENT_STORAGE, failure)
                    else -> throw failure
                }
            } finally {
                restoreGeneration.endRestore()
            }
        }
    }

    /**
     * Deletes exclusively the tables replaced by a backup restore and derived caches.
     * Deliberately preserves `portable_preferences` and all DataStore/credential configuration.
     */
    private suspend fun deleteReplaceableTables() {
        snapshotDao.deleteNotificationDeliveries()
        snapshotDao.deleteReleaseEvents()
        snapshotDao.deleteEpisodeProgress()
        snapshotDao.deleteMovieProgress()
        snapshotDao.deleteSeriesProgress()
        snapshotDao.deleteSeriesStateOverrides()
        snapshotDao.deleteRatings()
        snapshotDao.deleteMemberships()
        snapshotDao.deleteImportProvenanceRefs()
        snapshotDao.deleteBackgroundRefreshAttempts()
        snapshotDao.deleteEpisodes()
        snapshotDao.deleteSeasons()
        snapshotDao.deleteGenres()
        snapshotDao.deleteDetails()
        snapshotDao.deleteRefs()
        snapshotDao.deleteMedia()
        snapshotDao.deleteCalendarRefreshState()
    }

    /** v1 entries carry no type, but a v1 file cannot hold a movie and a series with one ID: the match is unique. */
    private fun Map<String, Long>.resolve(ref: BackupRef, type: MediaType?): Long = checkNotNull(
        if (type != null) this[ref.key(type)] else MediaType.entries.firstNotNullOfOrNull { this[ref.key(it)] }
    )

    suspend fun createPortableBackup(exportedAt: Instant): ByteArray = withContext(Dispatchers.IO) {
        val document = BackupDocument(
            formatId = BACKUP_FORMAT_ID,
            schemaVersion = BACKUP_SCHEMA_VERSION,
            exportedAt = exportedAt,
            data = readPortableData()
        )
        BackupJsonCodec.encode(document)
    }

    /**
     * Streams a minimal Backup JSON v4 snapshot directly to [outputFile] inside one coherent
     * Room transaction, then closes the transaction before any SAF/share interaction occurs.
     * Deletes [outputFile] if export fails.
     */
    suspend fun exportV4ToFile(
        exportedAt: Instant,
        outputFile: File,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES
    ): BackupV4Preview = withContext(Dispatchers.IO) {
        try {
            FileOutputStream(outputFile).use { stream ->
                exportV4ToStream(exportedAt, stream, maxBytes)
            }
        } catch (failure: Throwable) {
            outputFile.delete()
            throw failure
        }
    }

    /**
     * Streams a minimal Backup JSON v4 snapshot to [output] using keyset pagination and bounded
     * batches. Never materializes the full backup or global episode lists, performs no TMDB calls,
     * and does not mutate any database state.
     */
    suspend fun exportV4ToStream(
        exportedAt: Instant,
        output: OutputStream,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES
    ): BackupV4Preview = withContext(Dispatchers.IO) {
        database.withTransaction {
            BackupV4JsonWriter.open(output, exportedAt, maxBytes).use { writer ->
                writer.beginMovies()
                exportV4Movies(writer)
                writer.endMovies()

                writer.beginSeriesList()
                exportV4Series(writer)
                writer.endSeriesList()

                writer.finish()
            }
        }
    }

    private suspend fun exportV4Movies(writer: BackupV4JsonWriter.Session) {
        var afterMediaId = 0L
        while (true) {
            val batch = snapshotDao.getV4MovieBatch(afterMediaId, V4_MOVIE_BATCH_SIZE)
            if (batch.isEmpty()) break
            val tmdbIdByMedia = resolveTmdbIds(MediaType.MOVIE, batch.map { it.localMediaId })
            for (row in batch) {
                val ids = tmdbIdByMedia[row.localMediaId]
                    ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
                val rating = if (row.ratingValue != null && row.ratedAt != null && row.ratingUpdatedAt != null) {
                    BackupV4Rating(row.ratingValue, row.ratedAt, row.ratingUpdatedAt)
                } else {
                    null
                }
                writer.writeMovie(
                    BackupV4Movie(
                        tmdbId = ids.first(),
                        tmdbAliases = ids.drop(1),
                        title = row.title,
                        year = row.releaseYear,
                        addedAt = row.libraryAddedAt,
                        favorite = row.isFavorite,
                        favoriteAddedAt = row.favoriteAddedAt,
                        watchedAt = row.movieWatchedAt,
                        watchedDate = row.movieWatchedDate,
                        rating = rating
                    )
                )
            }
            afterMediaId = batch.last().localMediaId
            if (batch.size < V4_MOVIE_BATCH_SIZE) break
        }
    }

    private suspend fun exportV4Series(writer: BackupV4JsonWriter.Session) {
        var afterMediaId = 0L
        while (true) {
            val batch = snapshotDao.getV4SeriesBatch(afterMediaId, V4_SERIES_BATCH_SIZE)
            if (batch.isEmpty()) break
            val seriesIds = batch.map { it.localMediaId }
            val tmdbIdByMedia = resolveTmdbIds(MediaType.SERIES, seriesIds)

            // Streaming merge-join over watched episodes ordered by (local_media_id, season, episode).
            var episodePage = snapshotDao.getV4WatchedEpisodesBatch(
                seriesIds = seriesIds,
                afterMediaId = -1L,
                afterSeasonNumber = -1,
                afterEpisodeNumber = -1,
                limit = V4_EPISODE_BATCH_SIZE
            )
            var episodeIndex = 0

            suspend fun peekEpisode(): V4WatchedEpisodeExportRow? {
                if (episodeIndex < episodePage.size) return episodePage[episodeIndex]
                if (episodePage.size < V4_EPISODE_BATCH_SIZE) return null
                val last = episodePage.last()
                episodePage = snapshotDao.getV4WatchedEpisodesBatch(
                    seriesIds = seriesIds,
                    afterMediaId = last.localMediaId,
                    afterSeasonNumber = last.seasonNumber,
                    afterEpisodeNumber = last.episodeNumber,
                    limit = V4_EPISODE_BATCH_SIZE
                )
                episodeIndex = 0
                return episodePage.firstOrNull()
            }

            for (row in batch) {
                val ids = tmdbIdByMedia[row.localMediaId]
                    ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
                val rating = if (row.ratingValue != null && row.ratedAt != null && row.ratingUpdatedAt != null) {
                    BackupV4Rating(row.ratingValue, row.ratedAt, row.ratingUpdatedAt)
                } else {
                    null
                }
                writer.beginSeries(
                    BackupV4SeriesHeader(
                        tmdbId = ids.first(),
                        tmdbAliases = ids.drop(1),
                        title = row.title,
                        year = row.releaseYear,
                        addedAt = row.libraryAddedAt,
                        favorite = row.isFavorite,
                        favoriteAddedAt = row.favoriteAddedAt,
                        completedAt = row.seriesCompletedAt,
                        watchedDate = row.seriesWatchedDate,
                        abandoned = row.isAbandoned,
                        rating = rating
                    )
                )
                while (true) {
                    val nextEpisode = peekEpisode() ?: break
                    if (nextEpisode.localMediaId < row.localMediaId) {
                        episodeIndex++
                        continue
                    }
                    if (nextEpisode.localMediaId > row.localMediaId) break
                    if (nextEpisode.source != MediaSource.TMDB) {
                        throw BackupExportFailure(BackupFailureKind.VALIDATION)
                    }
                    val episodeTmdbId = parseCanonicalTmdbIdLongOrNull(nextEpisode.externalId)
                        ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
                    writer.writeWatchedEpisode(
                        BackupV4WatchedEpisode(
                            tmdbId = episodeTmdbId,
                            season = nextEpisode.seasonNumber,
                            episode = nextEpisode.episodeNumber,
                            watchedAt = nextEpisode.watchedAt
                        )
                    )
                    episodeIndex++
                }
                writer.endSeries()
            }

            afterMediaId = batch.last().localMediaId
            if (batch.size < V4_SERIES_BATCH_SIZE) break
        }
    }

    private suspend fun resolveTmdbIds(mediaType: MediaType, localMediaIds: List<Long>): Map<Long, List<Long>> {
        val refs = snapshotDao.getV4TmdbExternalRefs(mediaType, localMediaIds)
        val result = HashMap<Long, MutableList<Long>>(localMediaIds.size * 2)
        for (ref in refs) {
            val canonical = parseCanonicalTmdbIdLongOrNull(ref.externalId)
                ?: throw BackupExportFailure(BackupFailureKind.VALIDATION)
            result.getOrPut(ref.localMediaId) { mutableListOf() }.add(canonical)
        }
        return result
    }

    private companion object {
        const val BATCH_INSERT_SIZE = 500
        const val V4_MOVIE_BATCH_SIZE = 500
        const val V4_SERIES_BATCH_SIZE = 250
        const val V4_EPISODE_BATCH_SIZE = 1_000
    }

    private fun parseTheme(value: String): AppTheme = try {
        AppTheme.valueOf(value)
    } catch (_: Exception) {
        AppTheme.SYSTEM_DEFAULT
    }

    private fun parseProfileViewMode(value: String): ProfileViewMode = try {
        ProfileViewMode.valueOf(value)
    } catch (_: Exception) {
        ProfileViewMode.LIST
    }
}
