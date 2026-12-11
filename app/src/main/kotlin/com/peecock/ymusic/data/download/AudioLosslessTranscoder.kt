package com.peecock.ymusic.data.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Decodes downloaded audio streams (AAC/M4A/Opus/MP3) into 16-bit PCM using Android's
 * built-in MediaExtractor + MediaCodec and encodes valid standard RFC 9639 .flac or
 * RIFF .wav files without requiring any third-party native libraries.
 */
object AudioLosslessTranscoder {

    private const val FLAC_BLOCK_SIZE = 4096

    fun transcodeToFlac(
        inputFile: File,
        outputFile: File,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        return runCatching {
            val decoded = decodeToPcm16(inputFile) { p -> onProgress(p * 0.7f) } ?: return false
            onProgress(0.8f)
            FileOutputStream(outputFile).use { fos ->
                BufferedOutputStream(fos, 64 * 1024).use { bos ->
                    writePcm16AsFlac(
                        pcmBytes = decoded.pcmBytes,
                        sampleRate = decoded.sampleRate,
                        channels = decoded.channels,
                        out = bos
                    )
                }
            }
            onProgress(1f)
            outputFile.exists() && outputFile.length() > 64L
        }.getOrDefault(false)
    }

    fun transcodeToWav(
        inputFile: File,
        outputFile: File,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        return runCatching {
            val decoded = decodeToPcm16(inputFile) { p -> onProgress(p * 0.8f) } ?: return false
            FileOutputStream(outputFile).use { fos ->
                BufferedOutputStream(fos, 64 * 1024).use { bos ->
                    writePcm16AsWav(
                        pcmBytes = decoded.pcmBytes,
                        sampleRate = decoded.sampleRate,
                        channels = decoded.channels,
                        out = bos
                    )
                }
            }
            onProgress(1f)
            outputFile.exists() && outputFile.length() > 64L
        }.getOrDefault(false)
    }

    private data class DecodedPcm(
        val pcmBytes: ByteArray,
        val sampleRate: Int,
        val channels: Int
    )

    private fun decodeToPcm16(
        inputFile: File,
        onProgress: (Float) -> Unit
    ): DecodedPcm? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                audioFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream(2 * 1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                                if (durationUs > 0L && pts > 0L) {
                                    onProgress((pts.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val bytes = pcmOut.toByteArray()
            if (bytes.isEmpty()) return null
            return DecodedPcm(bytes, sampleRate, channels)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Writes 16-bit little-endian interleaved PCM as a standard RIFF WAV file.
     */
    fun writePcm16AsWav(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channels: Int,
        out: OutputStream
    ) {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataSize = pcmBytes.size
        val riffChunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(riffChunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }
        out.write(header.array())
        out.write(pcmBytes)
        out.flush()
    }

    /**
     * Writes 16-bit little-endian interleaved PCM as a valid RFC 9639 FLAC stream
     * using lossless VERBATIM subframes with exact MD5, CRC-8, and CRC-16 checksums.
     */
    fun writePcm16AsFlac(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channels: Int,
        out: OutputStream
    ) {
        val bytesPerSampleFrame = channels * 2
        val totalSamples = (pcmBytes.size / bytesPerSampleFrame).toLong()
        val alignedByteCount = (totalSamples * bytesPerSampleFrame).toInt()
        val md5 = MessageDigest.getInstance("MD5").digest(pcmBytes.copyOf(alignedByteCount))

        // 1. Magic "fLaC"
        out.write(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))

        // 2. Last metadata block header: isLast=1 (0x80) | type=0 (STREAMINFO), length=34
        out.write(byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x22))

        // 3. STREAMINFO block (34 bytes)
        val streamInfo = ByteArray(34)
        // min/max block size (16 bits each)
        streamInfo[0] = ((FLAC_BLOCK_SIZE shr 8) and 0xFF).toByte()
        streamInfo[1] = (FLAC_BLOCK_SIZE and 0xFF).toByte()
        streamInfo[2] = ((FLAC_BLOCK_SIZE shr 8) and 0xFF).toByte()
        streamInfo[3] = (FLAC_BLOCK_SIZE and 0xFF).toByte()
        // min/max frame size (24 bits each = 0 unknown)
        // sampleRate (20 bits) | (channels-1) (3 bits) | (bps-1) (5 bits) | totalSamples (36 bits)
        val sr = sampleRate and 0xFFFFF
        val chMinus1 = (channels - 1) and 0x7
        val bpsMinus1 = 15 // 16-bit
        streamInfo[10] = ((sr shr 12) and 0xFF).toByte()
        streamInfo[11] = ((sr shr 4) and 0xFF).toByte()
        streamInfo[12] = (((sr and 0x0F) shl 4) or (chMinus1 shl 1) or ((bpsMinus1 shr 4) and 0x01)).toByte()
        streamInfo[13] = (((bpsMinus1 and 0x0F) shl 4) or (((totalSamples shr 32) and 0x0FL).toInt())).toByte()
        streamInfo[14] = ((totalSamples shr 24) and 0xFFL).toByte()
        streamInfo[15] = ((totalSamples shr 16) and 0xFFL).toByte()
        streamInfo[16] = ((totalSamples shr 8) and 0xFFL).toByte()
        streamInfo[17] = (totalSamples and 0xFFL).toByte()
        System.arraycopy(md5, 0, streamInfo, 18, 16)
        out.write(streamInfo)

        // 4. Write lossless VERBATIM frames
        var sampleOffset = 0L
        var frameNumber = 0L
        val frameBuffer = ByteArrayOutputStream(FLAC_BLOCK_SIZE * channels * 2 + 64)

        while (sampleOffset < totalSamples) {
            frameBuffer.reset()
            val blockSamples = minOf(FLAC_BLOCK_SIZE.toLong(), totalSamples - sampleOffset).toInt()

            // Frame header
            // Sync code (14 bits: 11111111111110) + reserved (0) + blocking strategy (0=fixed)
            frameBuffer.write(0xFF)
            frameBuffer.write(0xF8)

            // Block size code (4 bits) + sample rate code (4 bits)
            val bsCode = if (blockSamples == 4096) 0x0C else 0x07 // 0x0C=4096, 0x07=16-bit (bs-1) at end
            val srCode = when (sampleRate) {
                44100 -> 0x09
                48000 -> 0x0A
                else -> 0x0D // 16-bit sample rate in Hz at end of header
            }
            frameBuffer.write((bsCode shl 4) or srCode)

            // Channel assignment (4 bits: 0=mono, 1=stereo L/R) + sample size (3 bits: 4=16-bit) + reserved(0)
            val chCode = if (channels == 2) 0x01 else 0x00
            frameBuffer.write((chCode shl 4) or (0x04 shl 1))

            // UTF-8 coded frame number
            writeUtf8Number(frameNumber, frameBuffer)

            if (bsCode == 0x07) {
                val bsMinus1 = blockSamples - 1
                frameBuffer.write((bsMinus1 shr 8) and 0xFF)
                frameBuffer.write(bsMinus1 and 0xFF)
            }
            if (srCode == 0x0D) {
                frameBuffer.write((sampleRate shr 8) and 0xFF)
                frameBuffer.write(sampleRate and 0xFF)
            }

            // Header CRC-8
            val headerBytes = frameBuffer.toByteArray()
            frameBuffer.write(crc8(headerBytes))

            // Subframes: for each channel, VERBATIM subframe header byte = 0b0_000001_0 = 0x02
            // Followed by blockSamples * 16-bit BIG-ENDIAN signed samples
            for (ch in 0 until channels) {
                frameBuffer.write(0x02)
                for (i in 0 until blockSamples) {
                    val pcmIndex = ((sampleOffset + i).toInt() * channels + ch) * 2
                    val lo = pcmBytes[pcmIndex].toInt() and 0xFF
                    val hi = pcmBytes[pcmIndex + 1].toInt() and 0xFF
                    // Convert little-endian PCM16 to big-endian FLAC sample
                    frameBuffer.write(hi)
                    frameBuffer.write(lo)
                }
            }

            // Frame footer CRC-16
            val fullFrameWithoutCrc = frameBuffer.toByteArray()
            val crc = crc16(fullFrameWithoutCrc)
            out.write(fullFrameWithoutCrc)
            out.write((crc shr 8) and 0xFF)
            out.write(crc and 0xFF)

            sampleOffset += blockSamples
            frameNumber += 1L
        }
        out.flush()
    }

    private fun writeUtf8Number(value: Long, out: OutputStream) {
        when {
            value < 0x80L -> out.write(value.toInt())
            value < 0x800L -> {
                out.write((0xC0 or ((value shr 6) and 0x1FL).toInt()))
                out.write((0x80 or (value and 0x3FL).toInt()))
            }
            value < 0x10000L -> {
                out.write((0xE0 or ((value shr 12) and 0x0FL).toInt()))
                out.write((0x80 or ((value shr 6) and 0x3FL).toInt()))
                out.write((0x80 or (value and 0x3FL).toInt()))
            }
            else -> {
                out.write((0xF0 or ((value shr 18) and 0x07L).toInt()))
                out.write((0x80 or ((value shr 12) and 0x3FL).toInt()))
                out.write((0x80 or ((value shr 6) and 0x3FL).toInt()))
                out.write((0x80 or (value and 0x3FL).toInt()))
            }
        }
    }

    internal fun crc8(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor 0x07) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc and 0xFF
    }

    internal fun crc16(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x8005) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }
}
