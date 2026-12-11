package com.peecock.ymusic.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.peecock.ymusic.R
import com.peecock.ymusic.data.download.MediaDownloadManager
import com.peecock.ymusic.data.model.ActiveDownloadTask
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.PlaylistSummary
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.ui.components.CreatePlaylistDialog
import com.peecock.ymusic.ui.components.TrackArtwork
import com.peecock.ymusic.ui.components.TrackListRow
import kotlinx.coroutines.flow.Flow

@Composable
fun LibraryScreen(
    favorites: List<Track>,
    playlists: List<PlaylistSummary>,
    downloads: List<DownloadedMedia>,
    activeDownloads: List<ActiveDownloadTask>,
    history: List<Track>,
    currentTrackId: String?,
    favoriteIds: Set<String>,
    bottomContentPadding: Dp,
    observePlaylistSongs: (String) -> Flow<List<Track>>,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayDownload: (DownloadedMedia) -> Unit,
    onDeleteDownload: (DownloadedMedia) -> Unit,
    onPlayList: (List<Track>, Boolean) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onTrackOptions: (Track, String?) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var activePlaylist by remember { mutableStateOf<PlaylistSummary?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var renamingPlaylist by remember { mutableStateOf<PlaylistSummary?>(null) }

    if (activePlaylist != null) {
        BackHandler { activePlaylist = null }
        val playlist = activePlaylist!!
        val playlistTracks by remember(playlist.id) { observePlaylistSongs(playlist.id) }
            .collectAsStateWithLifecycle(initialValue = emptyList())

        PlaylistDetailView(
            playlist = playlist,
            tracks = playlistTracks,
            currentTrackId = currentTrackId,
            favoriteIds = favoriteIds,
            bottomContentPadding = bottomContentPadding,
            onBack = { activePlaylist = null },
            onPlayTrack = { track -> onPlayTrack(track, playlistTracks) },
            onPlayAll = { onPlayList(playlistTracks, false) },
            onShuffleAll = { onPlayList(playlistTracks, true) },
            onToggleFavorite = onToggleFavorite,
            onTrackOptions = { track -> onTrackOptions(track, playlist.id) }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .testTag("library_screen")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.library),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            FilledTonalButton(
                onClick = { showCreateDialog = true },
                modifier = Modifier.testTag("library_new_playlist_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.new_playlist))
            }
        }

        val tabs = listOf(
            stringResource(R.string.favorites),
            stringResource(R.string.playlists),
            stringResource(R.string.downloads),
            stringResource(R.string.history)
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            tabs.forEachIndexed { index, label ->
                SegmentedButton(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                    modifier = Modifier.testTag("library_tab_$index")
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        when (selectedTab) {
            0 -> TrackCollectionTab(
                tracks = favorites,
                currentTrackId = currentTrackId,
                favoriteIds = favoriteIds,
                bottomContentPadding = bottomContentPadding,
                emptyIcon = Icons.Rounded.FavoriteBorder,
                emptyTitle = stringResource(R.string.empty_favorites_title),
                emptySubtitle = stringResource(R.string.empty_favorites_subtitle),
                onPlayTrack = { track -> onPlayTrack(track, favorites) },
                onPlayAll = { onPlayList(favorites, false) },
                onShuffleAll = { onPlayList(favorites, true) },
                onToggleFavorite = onToggleFavorite,
                onTrackOptions = { track -> onTrackOptions(track, null) }
            )

            1 -> {
                if (playlists.isEmpty()) {
                    EmptyLibraryCard(
                        icon = Icons.AutoMirrored.Rounded.QueueMusic,
                        title = stringResource(R.string.empty_playlists_title),
                        subtitle = stringResource(R.string.empty_playlists_subtitle)
                    )
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(
                            start = 20.dp,
                            end = 20.dp,
                            top = 8.dp,
                            bottom = bottomContentPadding + 16.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(playlists, key = { it.id }) { playlist ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surface,
                                tonalElevation = 2.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { activePlaylist = playlist }
                                    .testTag("playlist_card_${playlist.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TrackArtwork(
                                        url = playlist.coverUrl,
                                        contentDescription = playlist.name,
                                        modifier = Modifier.size(58.dp),
                                        cornerRadius = 12.dp
                                    )
                                    Spacer(modifier = Modifier.width(14.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = playlist.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "${playlist.songCount} tracks",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(onClick = { renamingPlaylist = playlist }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Edit,
                                            contentDescription = stringResource(R.string.rename),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    IconButton(onClick = { onDeletePlaylist(playlist.id) }) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = stringResource(R.string.delete),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            2 -> DownloadsTab(
                downloads = downloads,
                activeDownloads = activeDownloads,
                currentTrackId = currentTrackId,
                bottomContentPadding = bottomContentPadding,
                onPlayDownload = onPlayDownload,
                onDeleteDownload = onDeleteDownload
            )

            3 -> TrackCollectionTab(
                tracks = history,
                currentTrackId = currentTrackId,
                favoriteIds = favoriteIds,
                bottomContentPadding = bottomContentPadding,
                emptyIcon = Icons.Rounded.History,
                emptyTitle = stringResource(R.string.empty_history_title),
                emptySubtitle = stringResource(R.string.empty_history_subtitle),
                onPlayTrack = { track -> onPlayTrack(track, history) },
                onPlayAll = { onPlayList(history, false) },
                onShuffleAll = { onPlayList(history, true) },
                onToggleFavorite = onToggleFavorite,
                onTrackOptions = { track -> onTrackOptions(track, null) }
            )
        }
    }

    if (showCreateDialog) {
        CreatePlaylistDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = onCreatePlaylist
        )
    }

    renamingPlaylist?.let { target ->
        CreatePlaylistDialog(
            initialName = target.name,
            title = stringResource(R.string.rename),
            confirmLabel = stringResource(R.string.rename),
            onDismiss = { renamingPlaylist = null },
            onConfirm = { newName -> onRenamePlaylist(target.id, newName) }
        )
    }
}

@Composable
private fun PlaylistDetailView(
    playlist: PlaylistSummary,
    tracks: List<Track>,
    currentTrackId: String?,
    favoriteIds: Set<String>,
    bottomContentPadding: Dp,
    onBack: () -> Unit,
    onPlayTrack: (Track) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onTrackOptions: (Track) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .testTag("playlist_detail_view")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("playlist_detail_back")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${tracks.size} tracks",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        TrackCollectionTab(
            tracks = tracks,
            currentTrackId = currentTrackId,
            favoriteIds = favoriteIds,
            bottomContentPadding = bottomContentPadding,
            emptyIcon = Icons.AutoMirrored.Rounded.QueueMusic,
            emptyTitle = "This playlist is empty",
            emptySubtitle = "Open any song's menu to add tracks here.",
            onPlayTrack = onPlayTrack,
            onPlayAll = onPlayAll,
            onShuffleAll = onShuffleAll,
            onToggleFavorite = onToggleFavorite,
            onTrackOptions = onTrackOptions
        )
    }
}

@Composable
private fun TrackCollectionTab(
    tracks: List<Track>,
    currentTrackId: String?,
    favoriteIds: Set<String>,
    bottomContentPadding: Dp,
    emptyIcon: ImageVector,
    emptyTitle: String,
    emptySubtitle: String,
    onPlayTrack: (Track) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onTrackOptions: (Track) -> Unit
) {
    if (tracks.isEmpty()) {
        EmptyLibraryCard(icon = emptyIcon, title = emptyTitle, subtitle = emptySubtitle)
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(bottom = bottomContentPadding + 16.dp)
    ) {
        item(key = "actions_bar") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = onPlayAll,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.play_all))
                }
                FilledTonalButton(
                    onClick = onShuffleAll,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.shuffle))
                }
            }
        }
        items(tracks, key = { "lib_${it.id}" }) { track ->
            TrackListRow(
                track = track,
                isCurrentTrack = track.id == currentTrackId,
                isFavorite = track.id in favoriteIds,
                onClick = { onPlayTrack(track) },
                onFavoriteClick = { onToggleFavorite(track) },
                onMoreClick = { onTrackOptions(track) },
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }
    }
}

@Composable
private fun EmptyLibraryCard(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 64.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp)
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun DownloadsTab(
    downloads: List<DownloadedMedia>,
    activeDownloads: List<ActiveDownloadTask>,
    currentTrackId: String?,
    bottomContentPadding: Dp,
    onPlayDownload: (DownloadedMedia) -> Unit,
    onDeleteDownload: (DownloadedMedia) -> Unit
) {
    var filterType by remember { mutableStateOf<DownloadMediaType?>(null) }

    if (downloads.isEmpty() && activeDownloads.isEmpty()) {
        EmptyLibraryCard(
            icon = Icons.Rounded.DownloadForOffline,
            title = stringResource(R.string.empty_downloads_title),
            subtitle = stringResource(R.string.empty_downloads_subtitle)
        )
        return
    }

    val filtered = remember(downloads, filterType) {
        if (filterType == null) downloads else downloads.filter { it.mediaType == filterType }
    }

    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 6.dp,
            bottom = bottomContentPadding + 20.dp
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.testTag("downloads_list")
    ) {
        if (activeDownloads.isNotEmpty()) {
            item(key = "active_header") {
                Text(
                    text = "${stringResource(R.string.active_downloads)} (${activeDownloads.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
            items(activeDownloads, key = { "active_${it.key}" }) { task ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TrackArtwork(
                                url = task.track.thumbnailUrl,
                                contentDescription = task.track.title,
                                modifier = Modifier.size(46.dp),
                                cornerRadius = 10.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = task.track.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${task.formatLabel} • ${task.statusText}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "${(task.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { task.progress.coerceIn(0.03f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        if (downloads.isNotEmpty()) {
            item(key = "downloads_filter_row") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 2.dp)
                ) {
                    FilterChip(
                        selected = filterType == null,
                        onClick = { filterType = null },
                        label = { Text("All (${downloads.size})") }
                    )
                    FilterChip(
                        selected = filterType == DownloadMediaType.AUDIO,
                        onClick = { filterType = DownloadMediaType.AUDIO },
                        leadingIcon = {
                            Icon(Icons.Rounded.Audiotrack, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("Music") }
                    )
                    FilterChip(
                        selected = filterType == DownloadMediaType.VIDEO,
                        onClick = { filterType = DownloadMediaType.VIDEO },
                        leadingIcon = {
                            Icon(Icons.Rounded.Videocam, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("Videos") }
                    )
                }
            }
        }

        items(filtered, key = { "dl_${it.id}" }) { item ->
            val isCurrent = item.trackId == currentTrackId
            val isVideo = item.mediaType == DownloadMediaType.VIDEO
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isCurrent) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                } else {
                    MaterialTheme.colorScheme.surface
                },
                tonalElevation = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onPlayDownload(item) }
                    .testTag("download_item_${item.id}")
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.size(56.dp)) {
                        TrackArtwork(
                            url = item.thumbnailUrl,
                            contentDescription = item.title,
                            modifier = Modifier.fillMaxSize(),
                            cornerRadius = 12.dp
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (isVideo) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                Color.Black.copy(alpha = 0.72f)
                            },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(3.dp)
                        ) {
                            Icon(
                                imageVector = if (isVideo) Icons.Rounded.Videocam else Icons.Rounded.Audiotrack,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier
                                    .padding(2.dp)
                                    .size(12.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = item.artist,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = item.formatLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Text(
                                text = MediaDownloadManager.formatFileSize(item.fileSizeBytes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    IconButton(
                        onClick = { onDeleteDownload(item) },
                        modifier = Modifier.testTag("download_delete_${item.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.delete),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}
