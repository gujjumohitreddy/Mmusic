package com.peecock.ymusic.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.peecock.ymusic.BuildConfig
import com.peecock.ymusic.R
import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ContentCountry
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.ThemeMode
import com.peecock.ymusic.player.EqualizerUiState
import com.peecock.ymusic.player.PlaybackUiState
import com.peecock.ymusic.ui.components.formatTimeMs

@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    selectedCountries: List<ContentCountry>,
    playbackState: PlaybackUiState,
    equalizerState: EqualizerUiState,
    customHifiEndpoint: String = "",
    customQobuzEndpoint: String = "",
    bottomContentPadding: Dp,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onOpenCountryPicker: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onToggleAutoMix: () -> Unit,
    onSetDefaultPlaybackMode: (PlaybackMode) -> Unit,
    onSelectQuality: (AudioQuality) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSetSleepTimer: (Int?) -> Unit,
    onSaveCustomProviderEndpoints: (String, String) -> Unit = { _, _ -> },
    onClearHistory: () -> Unit,
    onClearSearchHistory: () -> Unit
) {
    val speedOptions = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    val timerOptions = listOf(null to "Off", 15 to "15 min", 30 to "30 min", 45 to "45 min", 60 to "60 min")
    var hifiDraft by remember(customHifiEndpoint) { mutableStateOf(customHifiEndpoint) }
    var qobuzDraft by remember(customQobuzEndpoint) { mutableStateOf(customQobuzEndpoint) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .testTag("settings_screen"),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 16.dp,
            bottom = bottomContentPadding + 24.dp
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "title") {
            Text(
                text = stringResource(R.string.settings),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        // Content Countries & Regions (India default + add other countries)
        item(key = "countries") {
            SettingsCard(title = "Content Countries & Regions") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenCountryPicker)
                        .padding(vertical = 8.dp)
                        .testTag("settings_open_country_picker"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Public,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedCountries.joinToString(", ") { it.name },
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "India is default • Tap to add or remove other countries",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Mornye Appearance & Theme Engine
        item(key = "appearance") {
            SettingsCard(title = stringResource(R.string.appearance)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Palette,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Choose your Mornye visual theme",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                ThemeMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectThemeMode(mode) }
                            .padding(vertical = 8.dp)
                            .testTag("theme_option_${mode.name.lowercase()}"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = themeMode == mode,
                            onClick = { onSelectThemeMode(mode) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = mode.label, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Mornye Audio Lab (Equalizer + AutoMix + Default Audio/Video Mode)
        item(key = "audio_lab") {
            SettingsCard(title = stringResource(R.string.mornye_audio_lab)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenEqualizer)
                        .padding(vertical = 10.dp)
                        .testTag("settings_open_equalizer"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Equalizer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "5-Band Equalizer & Bass Boost",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = if (equalizerState.enabled) "Active • Custom DSP profile" else "Tap to configure audio presets",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(text = "AutoMix Transitions", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "Blend consecutive tracks with smooth crossfade",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = playbackState.autoMixEnabled,
                        onCheckedChange = { onToggleAutoMix() },
                        modifier = Modifier.testTag("settings_automix_switch")
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Default Playback Mode",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PlaybackMode.entries.forEach { mode ->
                        val selected = playbackState.defaultPlaybackMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = { onSetDefaultPlaybackMode(mode) },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (mode == PlaybackMode.VIDEO) Icons.Rounded.Videocam else Icons.Rounded.MusicNote,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text(mode.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = Color.White,
                                selectedLeadingIconColor = Color.White
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                selectedBorderColor = Color.Transparent
                            ),
                            modifier = Modifier.testTag("default_mode_${mode.name.lowercase()}")
                        )
                    }
                }
            }
        }

        // Streaming Quality
        item(key = "quality") {
            SettingsCard(title = stringResource(R.string.audio_quality)) {
                AudioQuality.entries.forEach { quality ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectQuality(quality) }
                            .padding(vertical = 8.dp)
                            .testTag("quality_option_${quality.name.lowercase()}"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = playbackState.audioQuality == quality,
                            onClick = { onSelectQuality(quality) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = quality.label, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = quality.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Playback Speed
        item(key = "speed") {
            SettingsCard(title = stringResource(R.string.playback_speed)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Current: ${playbackState.playbackSpeed}x",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(speedOptions) { speed ->
                        val selected = playbackState.playbackSpeed == speed
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectSpeed(speed) },
                            label = { Text("${speed}x") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = Color.White
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                selectedBorderColor = Color.Transparent
                            )
                        )
                    }
                }
            }
        }

        // Sleep Timer
        item(key = "timer") {
            SettingsCard(title = stringResource(R.string.sleep_timer)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Timer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    val statusText = playbackState.sleepTimerRemainingMs?.let {
                        "Pausing in ${formatTimeMs(it)}"
                    } ?: stringResource(R.string.sleep_timer_off)
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(timerOptions) { (minutes, label) ->
                        val isActive = (minutes == null && playbackState.sleepTimerRemainingMs == null)
                        FilterChip(
                            selected = isActive,
                            onClick = { onSetSleepTimer(minutes) },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isActive,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                selectedBorderColor = Color.Transparent
                            )
                        )
                    }
                }
            }
        }

        // Integrated Open-Source Audio & Video Engines + Mornye Custom Endpoints
        item(key = "media_engines") {
            SettingsCard(title = "Media Sources & Mornye Endpoints") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Hub,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Built-in engines: NewPipeExtractor (YouTube, SoundCloud, Bandcamp), Mornye HiFi / Monochrome, InnerTube, Invidious, Piped, JioSaavn, Dailymotion, PeerTube, Vimeo, Audius & Archive.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = hifiDraft,
                    onValueChange = { hifiDraft = it },
                    label = { Text("Custom HiFi-API / Monochrome URL (optional)") },
                    placeholder = { Text("https://api.monochrome.tf") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_custom_hifi_input")
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = qobuzDraft,
                    onValueChange = { qobuzDraft = it },
                    label = { Text("Custom Qobuz REST API URL (optional)") },
                    placeholder = { Text("https://your-qobuz-api.example") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_custom_qobuz_input")
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { onSaveCustomProviderEndpoints(hifiDraft, qobuzDraft) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_save_endpoints_button")
                ) {
                    Text("Save Provider Endpoints")
                }
            }
        }

        // Local Library & Storage
        item(key = "data") {
            SettingsCard(title = "Local Library & History") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onClearHistory)
                        .padding(vertical = 12.dp)
                        .testTag("settings_clear_history"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.clear_history),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onClearSearchHistory)
                        .padding(vertical = 12.dp)
                        .testTag("settings_clear_search_history"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.clear_search_history),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }

        // About
        item(key = "about") {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = "MohiMusic ${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Hi-Fi audio & HD video playback, 5-band Equalizer, AutoMix, synced lyrics — no sign-in required",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}
