package com.peecock.ymusic.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.PlaylistSummary
import com.peecock.ymusic.data.model.Track
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "favorite_songs")
data class FavoriteSongEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String,
    val isVideo: Boolean = false,
    val addedAt: Long = System.currentTimeMillis()
) {
    fun toTrack(): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationText = durationText,
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl,
        isVideo = isVideo
    )
}

@Entity(tableName = "history_songs")
data class HistorySongEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String,
    val isVideo: Boolean = false,
    val playCount: Int = 1,
    val playedAt: Long = System.currentTimeMillis()
) {
    fun toTrack(): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationText = durationText,
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl,
        isVideo = isVideo
    )
}

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val coverUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "playlist_songs",
    primaryKeys = ["playlistId", "songId"],
    foreignKeys = [
        ForeignKey(
            entity = PlaylistEntity::class,
            parentColumns = ["id"],
            childColumns = ["playlistId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("playlistId")]
)
data class PlaylistSongEntity(
    val playlistId: String,
    val songId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String,
    val isVideo: Boolean = false,
    val addedAt: Long = System.currentTimeMillis()
) {
    fun toTrack(): Track = Track(
        id = songId,
        title = title,
        artist = artist,
        album = album,
        durationText = durationText,
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl,
        isVideo = isVideo
    )
}

@Entity(tableName = "search_history")
data class SearchHistoryEntity(
    @PrimaryKey val query: String,
    val searchedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "downloaded_media")
data class DownloadedMediaEntity(
    @PrimaryKey val id: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String,
    val mediaType: String,
    val formatLabel: String,
    val fileExtension: String,
    val filePath: String,
    val fileSizeBytes: Long = 0L,
    val downloadedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): DownloadedMedia = DownloadedMedia(
        id = id,
        trackId = trackId,
        title = title,
        artist = artist,
        album = album,
        durationText = durationText,
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl,
        mediaType = runCatching { DownloadMediaType.valueOf(mediaType) }.getOrDefault(DownloadMediaType.AUDIO),
        formatLabel = formatLabel,
        fileExtension = fileExtension,
        filePath = filePath,
        fileSizeBytes = fileSizeBytes,
        downloadedAt = downloadedAt
    )
}

data class PlaylistRow(
    val id: String,
    val name: String,
    val coverUrl: String?,
    val songCount: Int,
    val createdAt: Long
) {
    fun toSummary(): PlaylistSummary = PlaylistSummary(
        id = id,
        name = name,
        coverUrl = coverUrl,
        songCount = songCount,
        createdAt = createdAt
    )
}

@Dao
interface MusicLibraryDao {
    @Query("SELECT * FROM favorite_songs ORDER BY addedAt DESC")
    fun observeFavorites(): Flow<List<FavoriteSongEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM favorite_songs WHERE id = :songId)")
    suspend fun isFavorite(songId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFavorite(song: FavoriteSongEntity)

    @Query("DELETE FROM favorite_songs WHERE id = :songId")
    suspend fun deleteFavorite(songId: String)

    @Query("SELECT * FROM history_songs ORDER BY playedAt DESC LIMIT 100")
    fun observeHistory(): Flow<List<HistorySongEntity>>

    @Query("SELECT playCount FROM history_songs WHERE id = :songId")
    suspend fun getPlayCount(songId: String): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(song: HistorySongEntity)

    @Query("DELETE FROM history_songs")
    suspend fun clearHistory()

    @Query(
        """
        SELECT p.id, p.name, p.coverUrl, p.createdAt, COUNT(ps.songId) AS songCount
        FROM playlists p
        LEFT JOIN playlist_songs ps ON p.id = ps.playlistId
        GROUP BY p.id
        ORDER BY p.createdAt DESC
        """
    )
    fun observePlaylists(): Flow<List<PlaylistRow>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlaylist(playlist: PlaylistEntity)

    @Query("UPDATE playlists SET name = :name WHERE id = :playlistId")
    suspend fun renamePlaylist(playlistId: String, name: String)

    @Query("UPDATE playlists SET coverUrl = :coverUrl WHERE id = :playlistId")
    suspend fun updatePlaylistCover(playlistId: String, coverUrl: String?)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deletePlaylist(playlistId: String)

    @Query("SELECT * FROM playlist_songs WHERE playlistId = :playlistId ORDER BY addedAt DESC")
    fun observePlaylistSongs(playlistId: String): Flow<List<PlaylistSongEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylistSong(song: PlaylistSongEntity)

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId AND songId = :songId")
    suspend fun deletePlaylistSong(playlistId: String, songId: String)

    @Query("SELECT query FROM search_history ORDER BY searchedAt DESC LIMIT 15")
    fun observeSearchHistory(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSearchQuery(entry: SearchHistoryEntity)

    @Query("DELETE FROM search_history WHERE query = :query")
    suspend fun deleteSearchQuery(query: String)

    @Query("DELETE FROM search_history")
    suspend fun clearSearchHistory()

    @Query("SELECT * FROM downloaded_media ORDER BY downloadedAt DESC")
    fun observeDownloads(): Flow<List<DownloadedMediaEntity>>

    @Query("SELECT * FROM downloaded_media WHERE trackId = :trackId ORDER BY downloadedAt DESC")
    suspend fun getDownloadsForTrack(trackId: String): List<DownloadedMediaEntity>

    @Query("SELECT * FROM downloaded_media WHERE id = :id LIMIT 1")
    suspend fun getDownloadById(id: String): DownloadedMediaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownload(entity: DownloadedMediaEntity)

    @Query("DELETE FROM downloaded_media WHERE id = :id")
    suspend fun deleteDownload(id: String)
}

@Database(
    entities = [
        FavoriteSongEntity::class,
        HistorySongEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        SearchHistoryEntity::class,
        DownloadedMediaEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class YMusicDatabase : RoomDatabase() {
    abstract fun libraryDao(): MusicLibraryDao

    companion object {
        @Volatile
        private var instance: YMusicDatabase? = null

        fun getInstance(context: Context): YMusicDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    YMusicDatabase::class.java,
                    "ymusic_mornye_local.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}
