package com.peecock.ymusic.player

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import com.peecock.ymusic.data.model.EqualizerPreset
import com.peecock.ymusic.data.model.EqualizerPresets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

data class EqualizerUiState(
    val enabled: Boolean = false,
    val selectedPresetId: String = "mornye_hifi",
    val bandLevelsDb: List<Float> = EqualizerPresets.all[1].bandLevelsDb,
    val bassBoostPercent: Int = 20,
    val volumeNormalization: Boolean = true,
    val isHardwareAvailable: Boolean = true
)

class EqualizerEngine {
    private val _state = MutableStateFlow(EqualizerUiState())
    val state: StateFlow<EqualizerUiState> = _state.asStateFlow()

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var boundSessionId: Int = 0

    val bandLabels = listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz")

    fun attachToAudioSession(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == boundSessionId) return
        release()
        boundSessionId = audioSessionId
        val attached = runCatching {
            equalizer = Equalizer(0, audioSessionId)
            bassBoost = runCatching { BassBoost(0, audioSessionId) }.getOrNull()
            applyStateToHardware(_state.value)
            true
        }.getOrDefault(false)
        _state.update { it.copy(isHardwareAvailable = attached) }
    }

    fun setEnabled(enabled: Boolean) {
        _state.update { it.copy(enabled = enabled) }
        applyStateToHardware(_state.value)
    }

    fun selectPreset(preset: EqualizerPreset) {
        _state.update {
            it.copy(
                enabled = true,
                selectedPresetId = preset.id,
                bandLevelsDb = preset.bandLevelsDb
            )
        }
        applyStateToHardware(_state.value)
    }

    fun setBandLevel(bandIndex: Int, levelDb: Float) {
        val clamped = levelDb.coerceIn(-12f, 12f)
        _state.update { current ->
            val updated = current.bandLevelsDb.toMutableList()
            if (bandIndex in updated.indices) {
                updated[bandIndex] = clamped
            }
            current.copy(
                enabled = true,
                selectedPresetId = "custom",
                bandLevelsDb = updated
            )
        }
        applyStateToHardware(_state.value)
    }

    fun setBassBoost(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _state.update { it.copy(enabled = true, bassBoostPercent = clamped) }
        applyStateToHardware(_state.value)
    }

    fun setVolumeNormalization(enabled: Boolean) {
        _state.update { it.copy(volumeNormalization = enabled) }
    }

    private fun applyStateToHardware(ui: EqualizerUiState) {
        runCatching {
            val eq = equalizer ?: return@runCatching
            eq.enabled = ui.enabled
            val numBands = eq.numberOfBands.toInt().coerceAtLeast(0)
            val range = eq.bandLevelRange
            val minMb = range.getOrNull(0)?.toInt() ?: -1200
            val maxMb = range.getOrNull(1)?.toInt() ?: 1200
            for (i in 0 until minOf(numBands, ui.bandLevelsDb.size)) {
                val targetMb = (ui.bandLevelsDb[i] * 100f).roundToInt().coerceIn(minMb, maxMb).toShort()
                eq.setBandLevel(i.toShort(), targetMb)
            }
        }
        runCatching {
            val boost = bassBoost ?: return@runCatching
            boost.enabled = ui.enabled && ui.bassBoostPercent > 0
            if (boost.strengthSupported) {
                val strength = (ui.bassBoostPercent * 10).coerceIn(0, 1000).toShort()
                boost.setStrength(strength)
            }
        }
    }

    fun release() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        equalizer = null
        bassBoost = null
        boundSessionId = 0
    }
}
