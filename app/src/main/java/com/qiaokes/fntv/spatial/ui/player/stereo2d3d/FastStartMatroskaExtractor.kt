package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.ChunkIndex
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.min

/**
 * High-speed Matroska extractor for LAN / NAS / cloud-mounted MKV & WebM streams:
 *
 * 1. **Instant Font-Attachment Skip**: Stock [MatroskaExtractor] treats `Attachments`
 *    (`0x1941A469`, often 1–150 MiB of embedded `.ttf`/`.otf` fonts in anime/BD MKVs)
 *    as `ELEMENT_TYPE_UNKNOWN` and downloads every byte via `skipFully`. We intercept
 *    large `Attachments` and emit `Extractor.RESULT_SEEK` straight to the first video
 *    `Cluster`.
 * 2. **Non-Blocking Asynchronous `Cues` Index Load (when starting at 0ms)**: When an
 *    MKV places `Cues` (`0x1C53BB6B`) at the very end of the file, stock
 *    [MatroskaExtractor] blocks Frame 0 on a synchronous EOF seek (which stalls 8–10s
 *    on FUSE/cloud/HDD NAS mounts even when the first 20 MiB of video is already
 *    buffered). When [deferCuesSeek] is enabled, playback starts immediately from the
 *    first `Cluster` with a [DeferredMkvCuesSeekMap] while a background worker loads
 *    and parses the exact `Cues` `ChunkIndex` in parallel.
 */
@OptIn(UnstableApi::class)
internal class FastStartMatroskaExtractor(
    subtitleParserFactory: SubtitleParser.Factory = CinemaSubtitleParserFactory(),
    flags: Int = 0,
    private val deferCuesSeek: Boolean = false,
    private val cuesDataSourceFactory: DataSource.Factory? = null,
    private val streamUri: Uri? = null,
) : Extractor {
    private val effectiveFlags = if (deferCuesSeek && cuesDataSourceFactory != null && streamUri != null) {
        flags or MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES
    } else {
        flags
    }
    private val delegate = AttachmentSkippingMatroskaExtractor(subtitleParserFactory, effectiveFlags)
    private val released = AtomicBoolean(false)

    @Volatile
    private var activeCuesSource: DataSource? = null

    @Volatile
    private var cuesThread: Thread? = null

    @Volatile
    private var deferredSeekMap: DeferredMkvCuesSeekMap? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        if (!deferCuesSeek || cuesDataSourceFactory == null || streamUri == null) {
            delegate.init(output)
            return
        }
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    val cuesOffset = delegate.observedCuesOffset
                    val segOffset = delegate.observedSegmentContentPosition
                    val durationUs = seekMap.durationUs
                    if (!seekMap.isSeekable &&
                        !delegate.cuesParsedInline &&
                        cuesOffset > 0L &&
                        segOffset >= 0L &&
                        durationUs != C.TIME_UNSET &&
                        durationUs > 0L
                    ) {
                        val deferred = DeferredMkvCuesSeekMap(
                            durationUs = durationUs,
                            fallbackStartOffset = delegate.firstClusterHeaderOffset.coerceAtLeast(segOffset),
                        )
                        deferredSeekMap = deferred
                        output.seekMap(deferred)
                        startAsyncCuesLoad(
                            deferred = deferred,
                            uri = streamUri,
                            factory = cuesDataSourceFactory,
                            cuesOffset = cuesOffset,
                            segmentContentPosition = segOffset,
                            timecodeScaleNs = delegate.observedTimecodeScaleNs,
                            durationUs = durationUs,
                        )
                    } else {
                        output.seekMap(seekMap)
                    }
                }
            },
        )
    }

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

    override fun release() {
        if (released.compareAndSet(false, true)) {
            deferredSeekMap?.cancel()
            runCatching { activeCuesSource?.close() }
            activeCuesSource = null
            cuesThread?.interrupt()
            cuesThread = null
        }
        delegate.release()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        return try {
            delegate.read(input, seekPosition)
        } catch (_: SkipAttachmentSignal) {
            val targetOffset = delegate.consumeSkipTargetOffset()
            runCatching {
                Log.i(
                    TAG,
                    "Fast-skipping MKV font attachments via Range seek: " +
                        "${input.position} -> $targetOffset (${(targetOffset - input.position) / 1024} KiB skipped)",
                )
            }
            delegate.seek(targetOffset, 0L)
            seekPosition.position = targetOffset
            Extractor.RESULT_SEEK
        }
    }

    private fun startAsyncCuesLoad(
        deferred: DeferredMkvCuesSeekMap,
        uri: Uri,
        factory: DataSource.Factory,
        cuesOffset: Long,
        segmentContentPosition: Long,
        timecodeScaleNs: Long,
        durationUs: Long,
    ) {
        val worker = Thread(
            {
                val t0 = System.currentTimeMillis()
                var ds: DataSource? = null
                try {
                    if (released.get()) return@Thread
                    val created = factory.createDataSource()
                    ds = created
                    activeCuesSource = created
                    if (released.get()) {
                        runCatching { created.close() }
                        return@Thread
                    }
                    val spec = DataSpec.Builder()
                        .setUri(uri)
                        .setPosition(cuesOffset)
                        .setLength(MAX_CUES_FETCH_BYTES.toLong())
                        .build()
                    created.open(spec)
                    val out = ByteArrayOutputStream(64 * 1024)
                    val buf = ByteArray(32 * 1024)
                    var total = 0
                    var targetBytes = MAX_CUES_FETCH_BYTES
                    var headerChecked = false
                    while (total < targetBytes && !released.get()) {
                        val read = created.read(buf, 0, min(buf.size, targetBytes - total))
                        if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                        out.write(buf, 0, read)
                        total += read
                        if (!headerChecked && total >= 16) {
                            headerChecked = true
                            val headerBytes = out.toByteArray()
                            val declaredTotal = peekCuesElementTotalBytes(headerBytes)
                            if (declaredTotal in 1..MAX_CUES_FETCH_BYTES) {
                                targetBytes = declaredTotal
                            }
                        }
                    }
                    val exact = parseMkvCuesSeekMap(
                        data = out.toByteArray(),
                        segmentContentPosition = segmentContentPosition,
                        timecodeScaleNs = timecodeScaleNs,
                        durationUs = durationUs,
                    )
                    if (exact != null) {
                        deferred.install(exact)
                        runCatching {
                            Log.i(
                                TAG,
                                "Async MKV Cues index ready (${total}B at offset=$cuesOffset in ${System.currentTimeMillis() - t0}ms)",
                            )
                        }
                    } else {
                        deferred.markUnavailable()
                    }
                } catch (error: Throwable) {
                    deferred.markUnavailable()
                    if (!released.get()) {
                        runCatching {
                            Log.w(TAG, "Async MKV Cues load failed: ${error.message}")
                        }
                    }
                } finally {
                    if (activeCuesSource === ds) activeCuesSource = null
                    runCatching { ds?.close() }
                }
            },
            "fntv-mkv-cues",
        ).apply { isDaemon = true }
        cuesThread = worker
        worker.start()
    }

    private class SkipAttachmentSignal : IOException() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class AttachmentSkippingMatroskaExtractor(
        subtitleParserFactory: SubtitleParser.Factory,
        flags: Int,
    ) : MatroskaExtractor(subtitleParserFactory, flags) {
        private val masterElementType: Int = super.getElementType(ID_SEGMENT)
        private var skipTargetOffset: Long = -1L
        private val signal = SkipAttachmentSignal()
        private val seekIdScratch = ByteArray(4)
        private val blockTrackPeek = ByteArray(4)
        private var currentSeekId: Int = -1
        private var currentSeekRelPos: Long = -1L

        // Per-TrackEntry parsing state for Matroska ContentCompression (zlib / header stripping).
        private var inTrackEntry = false
        private var currentTrackNumber = -1
        private var currentTrackType = -1
        private var currentCodecId = ""
        private var currentRawCodecPrivate: ByteArray? = null
        private var activeEncoding: MutableContentEncoding? = null
        private val currentEncodings = ArrayList<MutableContentEncoding>(2)
        private val trackFrameDecoders = HashMap<Int, List<MkvFrameDecoder>>()

        @Volatile
        var observedSegmentContentPosition: Long = -1L
            private set

        @Volatile
        var observedCuesOffset: Long = -1L
            private set

        @Volatile
        var observedTimecodeScaleNs: Long = 1_000_000L
            private set

        @Volatile
        var firstClusterHeaderOffset: Long = 0L
            private set

        @Volatile
        var cuesParsedInline: Boolean = false
            private set

        fun consumeSkipTargetOffset(): Long {
            val target = skipTargetOffset
            skipTargetOffset = -1L
            return target
        }

        override fun getElementType(id: Int): Int {
            if (id == ID_ATTACHMENTS) return masterElementType
            return super.getElementType(id)
        }

        override fun isLevel1Element(id: Int): Boolean =
            id == ID_ATTACHMENTS || super.isLevel1Element(id)

        override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
            when (id) {
                ID_SEGMENT -> {
                    observedSegmentContentPosition = contentPosition
                }
                ID_SEEK -> {
                    currentSeekId = -1
                    currentSeekRelPos = -1L
                }
                ID_CLUSTER -> {
                    if (firstClusterHeaderOffset <= 0L && contentPosition > 12L) {
                        // Cluster ID is 4 bytes (0x1F43B675) + 1..8 VINT size bytes; fall back to 0 if unknown.
                        firstClusterHeaderOffset = observedSegmentContentPosition.coerceAtLeast(0L)
                    }
                }
                ID_TRACK_ENTRY -> {
                    inTrackEntry = true
                    currentTrackNumber = -1
                    currentTrackType = -1
                    currentCodecId = ""
                    currentRawCodecPrivate = null
                    activeEncoding = null
                    currentEncodings.clear()
                }
                ID_CONTENT_ENCODING -> {
                    if (inTrackEntry) {
                        activeEncoding = MutableContentEncoding()
                    }
                }
                ID_CONTENT_COMPRESSION -> {
                    // Per Matroska spec, ContentCompAlgo defaults to 0 (zlib) when omitted.
                    activeEncoding?.hasCompression = true
                    activeEncoding?.compAlgo = CONTENT_COMP_ALGO_ZLIB
                }
                ID_CONTENT_ENCRYPTION -> {
                    activeEncoding?.hasEncryption = true
                }
            }
            val skipTarget = resolveLargeAttachmentSkipTarget(id, contentPosition, contentSize)
            if (skipTarget > 0L) {
                skipTargetOffset = skipTarget
                throw signal
            }
            if (id == ID_ATTACHMENTS) return
            super.startMasterElement(id, contentPosition, contentSize)
        }

        override fun stringElement(id: Int, value: String) {
            if (id == ID_CODEC_ID && inTrackEntry) {
                currentCodecId = value
                if (value == CODEC_ID_SSA) {
                    // Media3 1.6.1 MatroskaExtractor handles S_TEXT/ASS (including SSA v4)
                    // but drops legacy S_TEXT/SSA tracks as unsupported.
                    super.stringElement(id, CODEC_ID_ASS)
                    return
                }
            }
            super.stringElement(id, value)
        }

        override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
            if (id == ID_SEEK_ID && contentSize in 1..4) {
                runCatching {
                    input.peekFully(seekIdScratch, 0, contentSize)
                    input.resetPeekPosition()
                    var parsed = 0
                    for (i in 0 until contentSize) {
                        parsed = (parsed shl 8) or (seekIdScratch[i].toInt() and 0xFF)
                    }
                    currentSeekId = parsed
                }
            } else if (id == ID_CONTENT_COMPRESSION_SETTINGS && inTrackEntry && contentSize in 0..MAX_CODEC_PRIVATE_BYTES) {
                val settings = ByteArray(contentSize)
                if (contentSize > 0) input.readFully(settings, 0, contentSize)
                activeEncoding?.compSettings = settings
                // Defer forwarding until endMasterElement(ID_TRACK_ENTRY) so scope=2-only
                // header stripping never leaks into frame sampleStrippedBytes.
                return
            } else if (id == ID_CODEC_PRIVATE && inTrackEntry && contentSize in 0..MAX_CODEC_PRIVATE_BYTES) {
                val raw = ByteArray(contentSize)
                if (contentSize > 0) input.readFully(raw, 0, contentSize)
                // Defer forwarding until endMasterElement(ID_TRACK_ENTRY) so ContentEncodings
                // with scope=2/3 (compressed CodecPrivate) can be decompressed regardless of element order.
                currentRawCodecPrivate = raw
                return
            } else if ((id == ID_BLOCK || id == ID_SIMPLE_BLOCK) &&
                trackFrameDecoders.isNotEmpty() &&
                contentSize in 5..MAX_COMPRESSED_BLOCK_BYTES
            ) {
                val peekLen = min(4, contentSize)
                input.peekFully(blockTrackPeek, 0, peekLen)
                input.resetPeekPosition()
                val trackVint = readEbmlSize(blockTrackPeek, 0, peekLen)
                val decoders = trackVint?.first?.toInt()?.let { trackFrameDecoders[it] }
                if (decoders != null) {
                    val startPos = input.position
                    val rawBlock = ByteArray(contentSize)
                    input.readFully(rawBlock, 0, contentSize)
                    val decodedBlock = decodeCompressedMatroskaBlock(rawBlock, decoders)
                    super.binaryElement(id, decodedBlock.size, byteArrayExtractorInput(decodedBlock, startPos))
                    return
                }
            }
            super.binaryElement(id, contentSize, input)
        }

        override fun integerElement(id: Int, value: Long) {
            when (id) {
                ID_SEEK_POSITION -> currentSeekRelPos = value
                ID_TIMECODE_SCALE -> if (value > 0L) observedTimecodeScaleNs = value
                ID_TRACK_NUMBER -> if (inTrackEntry) currentTrackNumber = value.toInt()
                ID_TRACK_TYPE -> if (inTrackEntry) currentTrackType = value.toInt()
                ID_CONTENT_ENCODING_ORDER -> {
                    activeEncoding?.order = value.toInt()
                    if (value != 0L && currentTrackType == TRACK_TYPE_SUBTITLE) return
                }
                ID_CONTENT_ENCODING_SCOPE -> {
                    activeEncoding?.scope = value.toInt()
                    // Stock MatroskaExtractor rejects scope 2 (CodecPrivate) and 3 (both).
                    if (value == 2L || value == 3L) return
                }
                ID_CONTENT_COMPRESSION_ALGORITHM -> {
                    activeEncoding?.compAlgo = value.toInt()
                    // Stock MatroskaExtractor rejects explicit ContentCompAlgo=0 (zlib).
                    if (value == CONTENT_COMP_ALGO_ZLIB.toLong()) return
                }
            }
            super.integerElement(id, value)
        }

        override fun endMasterElement(id: Int) {
            if (id == ID_ATTACHMENTS) return
            when (id) {
                ID_SEEK -> {
                    if (currentSeekId == ID_CUES && currentSeekRelPos >= 0L && observedSegmentContentPosition >= 0L) {
                        observedCuesOffset = observedSegmentContentPosition + currentSeekRelPos
                    }
                }
                ID_CUES -> {
                    cuesParsedInline = true
                }
                ID_CONTENT_ENCODING -> {
                    activeEncoding?.let { currentEncodings.add(it) }
                    activeEncoding = null
                }
                ID_TRACK_ENTRY -> {
                    finishTrackEntryBeforeInit()
                    inTrackEntry = false
                }
            }
            super.endMasterElement(id)
        }

        private fun finishTrackEntryBeforeInit() {
            // Matroska applies ContentEncodings in ascending order when muxing;
            // decode in descending order (highest ContentEncodingOrder first).
            val ordered = currentEncodings.sortedByDescending { it.order }

            val rawCodecPrivate = currentRawCodecPrivate
            currentRawCodecPrivate = null
            if (rawCodecPrivate != null) {
                val privateDecoders = ordered.mapNotNull { enc ->
                    if (!enc.hasCompression || enc.hasEncryption || (enc.scope and 2) == 0) return@mapNotNull null
                    enc.toFrameDecoder()
                }
                val decodedPrivate = if (privateDecoders.isEmpty()) {
                    rawCodecPrivate
                } else {
                    applyFrameDecoders(rawCodecPrivate, 0, rawCodecPrivate.size, privateDecoders) ?: rawCodecPrivate
                }
                super.binaryElement(ID_CODEC_PRIVATE, decodedPrivate.size, byteArrayExtractorInput(decodedPrivate))
            }

            if (currentTrackNumber >= 0 && ordered.isNotEmpty()) {
                val isTextSubtitle = currentCodecId == CODEC_ID_SUBRIP ||
                    currentCodecId == CODEC_ID_ASS ||
                    currentCodecId == CODEC_ID_SSA ||
                    currentCodecId == CODEC_ID_VTT
                val frameDecoders = ordered.mapNotNull { enc ->
                    if (!enc.hasCompression || enc.hasEncryption || (enc.scope and 1) == 0) return@mapNotNull null
                    when (enc.compAlgo) {
                        CONTENT_COMP_ALGO_ZLIB -> MkvFrameDecoder.Zlib
                        // MatroskaExtractor.writeSampleData skips sampleStrippedBytes for S_TEXT/*
                        // tracks, while applying it natively for video/audio/binary subtitle tracks.
                        CONTENT_COMP_ALGO_HEADER_STRIPPING -> {
                            val settings = enc.compSettings
                            if (isTextSubtitle) {
                                settings?.let { MkvFrameDecoder.HeaderStrip(it) }
                            } else {
                                if (settings != null) {
                                    super.binaryElement(
                                        ID_CONTENT_COMPRESSION_SETTINGS,
                                        settings.size,
                                        byteArrayExtractorInput(settings),
                                    )
                                }
                                null
                            }
                        }
                        else -> null
                    }
                }
                if (frameDecoders.isNotEmpty()) {
                    trackFrameDecoders[currentTrackNumber] = frameDecoders
                    runCatching {
                        Log.i(
                            TAG,
                            "MKV ContentCompression decompressor enabled: track=#$currentTrackNumber " +
                                "codec=$currentCodecId steps=${frameDecoders.size}",
                        )
                    }
                }
            }
            currentEncodings.clear()
            activeEncoding = null
        }

        private class MutableContentEncoding(
            var order: Int = 0,
            var scope: Int = 1,
            var hasCompression: Boolean = false,
            var hasEncryption: Boolean = false,
            var compAlgo: Int = CONTENT_COMP_ALGO_ZLIB,
            var compSettings: ByteArray? = null,
        ) {
            fun toFrameDecoder(): MkvFrameDecoder? = when (compAlgo) {
                CONTENT_COMP_ALGO_ZLIB -> MkvFrameDecoder.Zlib
                CONTENT_COMP_ALGO_HEADER_STRIPPING -> compSettings?.let { MkvFrameDecoder.HeaderStrip(it) }
                else -> null
            }
        }
    }

    internal sealed class MkvFrameDecoder {
        data object Zlib : MkvFrameDecoder()
        class HeaderStrip(val strippedHeader: ByteArray) : MkvFrameDecoder()
    }

    companion object {
        private const val TAG = "Cinema4KEngine"
        internal const val ID_SEGMENT = 0x18538067
        internal const val ID_ATTACHMENTS = 0x1941A469
        internal const val ID_SEEK = 0x4DBB
        internal const val ID_SEEK_ID = 0x53AB
        internal const val ID_SEEK_POSITION = 0x53AC
        internal const val ID_CUES = 0x1C53BB6B
        internal const val ID_CLUSTER = 0x1F43B675
        internal const val ID_TIMECODE_SCALE = 0x2AD7B1
        internal const val ID_CUE_POINT = 0xBB
        internal const val ID_CUE_TIME = 0xB3
        internal const val ID_CUE_TRACK_POSITIONS = 0xB7
        internal const val ID_CUE_CLUSTER_POSITION = 0xF1
        internal const val ID_TRACK_ENTRY = 0xAE
        internal const val ID_TRACK_NUMBER = 0xD7
        internal const val ID_TRACK_TYPE = 0x83
        internal const val ID_CODEC_ID = 0x86
        internal const val ID_CODEC_PRIVATE = 0x63A2
        internal const val ID_CONTENT_ENCODINGS = 0x6D80
        internal const val ID_CONTENT_ENCODING = 0x6240
        internal const val ID_CONTENT_ENCODING_ORDER = 0x5031
        internal const val ID_CONTENT_ENCODING_SCOPE = 0x5032
        internal const val ID_CONTENT_COMPRESSION = 0x5034
        internal const val ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254
        internal const val ID_CONTENT_COMPRESSION_SETTINGS = 0x4255
        internal const val ID_CONTENT_ENCRYPTION = 0x5035
        internal const val ID_BLOCK = 0xA1
        internal const val ID_SIMPLE_BLOCK = 0xA3
        internal const val TRACK_TYPE_SUBTITLE = 17
        internal const val CONTENT_COMP_ALGO_ZLIB = 0
        internal const val CONTENT_COMP_ALGO_HEADER_STRIPPING = 3
        private const val CODEC_ID_SUBRIP = "S_TEXT/UTF8"
        private const val CODEC_ID_ASS = "S_TEXT/ASS"
        private const val CODEC_ID_SSA = "S_TEXT/SSA"
        private const val CODEC_ID_VTT = "S_TEXT/WEBVTT"
        internal const val MIN_ATTACHMENT_SEEK_SKIP_BYTES = 128L * 1024L
        private const val MAX_REASONABLE_ATTACHMENT_BYTES = 2L * 1024L * 1024L * 1024L
        private const val MAX_CUES_FETCH_BYTES = 4 * 1024 * 1024
        private const val MAX_CODEC_PRIVATE_BYTES = 2 * 1024 * 1024
        private const val MAX_COMPRESSED_BLOCK_BYTES = 4 * 1024 * 1024
        private const val MAX_DECOMPRESSED_FRAME_BYTES = 4 * 1024 * 1024

        private fun byteArrayExtractorInput(bytes: ByteArray, position: Long = 0L): ExtractorInput {
            var cursor = 0
            val reader = DataReader { buffer, offset, readLength ->
                val remaining = bytes.size - cursor
                if (remaining <= 0) {
                    C.RESULT_END_OF_INPUT
                } else {
                    val count = min(remaining, readLength)
                    System.arraycopy(bytes, cursor, buffer, offset, count)
                    cursor += count
                    count
                }
            }
            return DefaultExtractorInput(reader, position, position + bytes.size)
        }

        internal fun inflateZlib(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
            maxOutputBytes: Int = MAX_DECOMPRESSED_FRAME_BYTES,
        ): ByteArray? {
            if (length <= 0 || offset < 0 || offset + length > data.size) return null
            val inflater = Inflater()
            try {
                inflater.setInput(data, offset, length)
                val out = ByteArrayOutputStream(min(maxOutputBytes, maxOf(length * 2, 64)))
                val chunk = ByteArray(4096)
                while (!inflater.finished()) {
                    val written = try {
                        inflater.inflate(chunk)
                    } catch (_: DataFormatException) {
                        return null
                    }
                    if (written > 0) {
                        if (out.size() + written > maxOutputBytes) return null
                        out.write(chunk, 0, written)
                    } else if (inflater.finished()) {
                        break
                    } else if (inflater.needsInput() || inflater.needsDictionary()) {
                        return null
                    }
                }
                return out.toByteArray()
            } finally {
                inflater.end()
            }
        }

        internal fun applyFrameDecoders(
            data: ByteArray,
            offset: Int,
            length: Int,
            decoders: List<MkvFrameDecoder>,
        ): ByteArray? {
            var current = data.copyOfRange(offset, offset + length)
            for (decoder in decoders) {
                current = when (decoder) {
                    MkvFrameDecoder.Zlib -> inflateZlib(current) ?: return null
                    is MkvFrameDecoder.HeaderStrip -> {
                        val prefix = decoder.strippedHeader
                        if (prefix.isEmpty()) {
                            current
                        } else {
                            val combined = ByteArray(prefix.size + current.size)
                            System.arraycopy(prefix, 0, combined, 0, prefix.size)
                            System.arraycopy(current, 0, combined, prefix.size, current.size)
                            combined
                        }
                    }
                }
            }
            return current
        }

        /**
         * Decompresses a Matroska Block/SimpleBlock payload before handing it back to
         * stock [MatroskaExtractor], preventing both raw binary mojibake and the 0x00
         * null-terminator truncation in `MatroskaExtractor.commitSampleToOutput()`.
         */
        internal fun decodeCompressedMatroskaBlock(
            rawBlock: ByteArray,
            decoders: List<MkvFrameDecoder>,
        ): ByteArray {
            if (decoders.isEmpty() || rawBlock.size < 4) return rawBlock
            val trackVint = readEbmlSize(rawBlock, 0, rawBlock.size) ?: return rawBlock
            val headerLen = trackVint.second + 3
            if (headerLen > rawBlock.size) return rawBlock
            val flags = rawBlock[trackVint.second + 2].toInt() and 0xFF
            val lacing = (flags and 0x06) ushr 1
            if (lacing == 0) {
                val decodedFrame = applyFrameDecoders(
                    data = rawBlock,
                    offset = headerLen,
                    length = rawBlock.size - headerLen,
                    decoders = decoders,
                ) ?: return rawBlock
                val result = ByteArray(headerLen + decodedFrame.size)
                System.arraycopy(rawBlock, 0, result, 0, headerLen)
                System.arraycopy(decodedFrame, 0, result, headerLen, decodedFrame.size)
                return result
            }
            val parsedFrames = parseLacedFrames(rawBlock, headerLen, lacing) ?: return rawBlock
            val decodedFrames = ArrayList<ByteArray>(parsedFrames.size)
            for ((frameStart, frameLen) in parsedFrames) {
                val decoded = applyFrameDecoders(rawBlock, frameStart, frameLen, decoders) ?: return rawBlock
                decodedFrames.add(decoded)
            }
            if (decodedFrames.size == 1) {
                val single = decodedFrames[0]
                val result = ByteArray(headerLen + single.size)
                System.arraycopy(rawBlock, 0, result, 0, headerLen)
                result[trackVint.second + 2] = (flags and 0xF9).toByte()
                System.arraycopy(single, 0, result, headerLen, single.size)
                return result
            }
            // Re-pack laced frames using Xiph lacing (lacing=1) so variable decompressed sizes fit cleanly.
            val out = ByteArrayOutputStream(rawBlock.size * 2)
            out.write(rawBlock, 0, headerLen - 1)
            out.write((flags and 0xF9) or 0x02)
            out.write((decodedFrames.size - 1) and 0xFF)
            for (i in 0 until decodedFrames.size - 1) {
                var remaining = decodedFrames[i].size
                while (remaining >= 255) {
                    out.write(255)
                    remaining -= 255
                }
                out.write(remaining)
            }
            for (frame in decodedFrames) {
                out.write(frame)
            }
            return out.toByteArray()
        }

        private fun parseLacedFrames(
            block: ByteArray,
            headerLen: Int,
            lacing: Int,
        ): List<Pair<Int, Int>>? {
            if (headerLen >= block.size) return null
            val frameCount = (block[headerLen].toInt() and 0xFF) + 1
            var pos = headerLen + 1
            val sizes = IntArray(frameCount)
            when (lacing) {
                1 -> { // Xiph lacing
                    var total = 0
                    for (i in 0 until frameCount - 1) {
                        var size = 0
                        while (true) {
                            if (pos >= block.size) return null
                            val b = block[pos++].toInt() and 0xFF
                            size += b
                            if (b != 255) break
                        }
                        sizes[i] = size
                        total += size
                    }
                    val lastSize = block.size - pos - total
                    if (lastSize < 0) return null
                    sizes[frameCount - 1] = lastSize
                }
                2 -> { // Fixed-size lacing
                    val payloadBytes = block.size - pos
                    if (payloadBytes < 0 || payloadBytes % frameCount != 0) return null
                    val each = payloadBytes / frameCount
                    sizes.fill(each)
                }
                3 -> { // EBML lacing
                    var total = 0
                    var prevSize = 0L
                    for (i in 0 until frameCount - 1) {
                        val rawSize = readEbmlSize(block, pos, block.size) ?: return null
                        if (rawSize.first < 0L) return null
                        pos += rawSize.second
                        val size = if (i == 0) {
                            rawSize.first
                        } else {
                            val bias = (1L shl (7 * rawSize.second - 1)) - 1L
                            prevSize + (rawSize.first - bias)
                        }
                        if (size < 0L || size > block.size) return null
                        prevSize = size
                        sizes[i] = size.toInt()
                        total += sizes[i]
                    }
                    val lastSize = block.size - pos - total
                    if (lastSize < 0) return null
                    sizes[frameCount - 1] = lastSize
                }
                else -> return null
            }
            val frames = ArrayList<Pair<Int, Int>>(frameCount)
            var cursor = pos
            for (size in sizes) {
                if (cursor + size > block.size) return null
                frames.add(cursor to size)
                cursor += size
            }
            return frames
        }

        internal fun resolveLargeAttachmentSkipTarget(
            id: Int,
            contentPosition: Long,
            contentSize: Long,
        ): Long {
            if (id != ID_ATTACHMENTS || contentPosition < 0L) return -1L
            if (contentSize == C.LENGTH_UNSET.toLong() ||
                contentSize !in MIN_ATTACHMENT_SEEK_SKIP_BYTES..MAX_REASONABLE_ATTACHMENT_BYTES
            ) {
                return -1L
            }
            return contentPosition + contentSize
        }

        internal fun peekCuesElementTotalBytes(data: ByteArray): Int {
            val idAndLen = readEbmlId(data, 0, data.size) ?: return -1
            if (idAndLen.first.toInt() != ID_CUES) return -1
            val sizeAndLen = readEbmlSize(data, idAndLen.second, data.size) ?: return -1
            val contentSize = sizeAndLen.first
            if (contentSize <= 0L || contentSize > MAX_CUES_FETCH_BYTES.toLong()) return -1
            return (idAndLen.second + sizeAndLen.second + contentSize).toInt()
        }

        internal fun parseMkvCuesSeekMap(
            data: ByteArray,
            segmentContentPosition: Long,
            timecodeScaleNs: Long,
            durationUs: Long,
        ): ChunkIndex? {
            if (data.isEmpty() || segmentContentPosition < 0L || durationUs <= 0L) return null
            val scaleNs = if (timecodeScaleNs > 0L) timecodeScaleNs else 1_000_000L
            val rootId = readEbmlId(data, 0, data.size) ?: return null
            if (rootId.first.toInt() != ID_CUES) return null
            val rootSize = readEbmlSize(data, rootId.second, data.size) ?: return null
            var pos = rootId.second + rootSize.second
            val cuesLimit = if (rootSize.first > 0L) {
                min(data.size.toLong(), pos.toLong() + rootSize.first).toInt()
            } else {
                data.size
            }

            val timesList = ArrayList<Long>(256)
            val offsetsList = ArrayList<Long>(256)

            while (pos < cuesLimit) {
                val cpId = readEbmlId(data, pos, cuesLimit) ?: break
                pos += cpId.second
                val cpSize = readEbmlSize(data, pos, cuesLimit) ?: break
                pos += cpSize.second
                if (cpSize.first < 0L) break
                val cpEnd = min(cuesLimit.toLong(), pos.toLong() + cpSize.first).toInt()
                if (cpId.first.toInt() == ID_CUE_POINT) {
                    var cueTime = -1L
                    var cueClusterRel = -1L
                    var sub = pos
                    while (sub < cpEnd) {
                        val childId = readEbmlId(data, sub, cpEnd) ?: break
                        sub += childId.second
                        val childSize = readEbmlSize(data, sub, cpEnd) ?: break
                        sub += childSize.second
                        if (childSize.first < 0L || sub + childSize.first > cpEnd) break
                        val cLen = childSize.first.toInt()
                        when (childId.first.toInt()) {
                            ID_CUE_TIME -> {
                                cueTime = readUnsignedInt(data, sub, cLen)
                            }
                            ID_CUE_TRACK_POSITIONS -> {
                                if (cueClusterRel < 0L) {
                                    var tp = sub
                                    val tpEnd = sub + cLen
                                    while (tp < tpEnd) {
                                        val tpId = readEbmlId(data, tp, tpEnd) ?: break
                                        tp += tpId.second
                                        val tpSize = readEbmlSize(data, tp, tpEnd) ?: break
                                        tp += tpSize.second
                                        if (tpSize.first < 0L || tp + tpSize.first > tpEnd) break
                                        val tpLen = tpSize.first.toInt()
                                        if (tpId.first.toInt() == ID_CUE_CLUSTER_POSITION) {
                                            cueClusterRel = readUnsignedInt(data, tp, tpLen)
                                            break
                                        }
                                        tp += tpLen
                                    }
                                }
                            }
                        }
                        sub += cLen
                    }
                    if (cueTime >= 0L && cueClusterRel >= 0L) {
                        val timeUs = Util.scaleLargeTimestamp(cueTime, scaleNs, 1_000L)
                        val absOffset = segmentContentPosition + cueClusterRel
                        if (timesList.isEmpty() || timeUs > timesList.last()) {
                            timesList.add(timeUs)
                            offsetsList.add(absOffset)
                        }
                    }
                }
                pos = cpEnd
            }

            val count = timesList.size
            if (count == 0) return null
            val sizes = IntArray(count)
            val offsets = LongArray(count)
            val durations = LongArray(count)
            val times = LongArray(count)
            for (i in 0 until count) {
                times[i] = timesList[i]
                offsets[i] = offsetsList[i]
            }
            for (i in 0 until count - 1) {
                sizes[i] = (offsets[i + 1] - offsets[i]).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                durations[i] = (times[i + 1] - times[i]).coerceAtLeast(0L)
            }
            sizes[count - 1] = if (count > 1) sizes[count - 2] else 0
            durations[count - 1] = (durationUs - times[count - 1]).coerceAtLeast(0L)
            return ChunkIndex(sizes, offsets, durations, times)
        }

        private fun readEbmlId(data: ByteArray, offset: Int, limit: Int): Pair<Long, Int>? {
            if (offset >= limit) return null
            val b0 = data[offset].toInt() and 0xFF
            if (b0 == 0) return null
            var mask = 0x80
            var len = 1
            while (len <= 4 && (b0 and mask) == 0) {
                mask = mask ushr 1
                len++
            }
            if (len > 4 || offset + len > limit) return null
            var value = b0.toLong()
            for (i in 1 until len) {
                value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
            }
            return value to len
        }

        private fun readEbmlSize(data: ByteArray, offset: Int, limit: Int): Pair<Long, Int>? {
            if (offset >= limit) return null
            val b0 = data[offset].toInt() and 0xFF
            if (b0 == 0) return null
            var mask = 0x80
            var len = 1
            while (len <= 8 && (b0 and mask) == 0) {
                mask = mask ushr 1
                len++
            }
            if (len > 8 || offset + len > limit) return null
            var value = (b0 and mask.inv()).toLong()
            var allOnes = value == (mask - 1).toLong()
            for (i in 1 until len) {
                val b = data[offset + i].toInt() and 0xFF
                if (b != 0xFF) allOnes = false
                value = (value shl 8) or b.toLong()
            }
            return (if (allOnes) -1L else value) to len
        }

        private fun readUnsignedInt(data: ByteArray, offset: Int, length: Int): Long {
            if (length !in 0..8) return -1L
            var value = 0L
            for (i in 0 until length) {
                value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
            }
            return value
        }
    }
}

@OptIn(UnstableApi::class)
internal class DeferredMkvCuesSeekMap(
    private val durationUs: Long,
    private val fallbackStartOffset: Long,
) : SeekMap {
    private val readyLatch = CountDownLatch(1)

    @Volatile
    private var delegate: SeekMap? = null

    fun install(exactSeekMap: SeekMap) {
        delegate = exactSeekMap
        readyLatch.countDown()
    }

    fun markUnavailable() {
        readyLatch.countDown()
    }

    fun cancel() {
        readyLatch.countDown()
    }

    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        delegate?.let { return it.getSeekPoints(timeUs) }
        if (timeUs <= 0L) {
            return SeekMap.SeekPoints(SeekPoint(0L, fallbackStartOffset))
        }
        runCatching { readyLatch.await(12, TimeUnit.SECONDS) }
        delegate?.let { return it.getSeekPoints(timeUs) }
        return SeekMap.SeekPoints(SeekPoint(0L, fallbackStartOffset))
    }
}

@OptIn(UnstableApi::class)
internal class CinemaExtractorsFactory(
    initialSubtitleParserFactory: SubtitleParser.Factory = CinemaSubtitleParserFactory(),
    private val cuesDataSourceFactory: DataSource.Factory? = null,
    private val deferMkvCuesSeek: Boolean = false,
) : ExtractorsFactory {
    private val defaultFactory = DefaultExtractorsFactory()
        .setSubtitleParserFactory(initialSubtitleParserFactory)

    @Volatile
    private var subtitleParserFactory: SubtitleParser.Factory = initialSubtitleParserFactory

    @Volatile
    private var transcodeTextTracks: Boolean = true

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Media3 ExtractorsFactory")
    override fun experimentalSetTextTrackTranscodingEnabled(
        textTrackTranscodingEnabled: Boolean,
    ): ExtractorsFactory {
        transcodeTextTracks = textTrackTranscodingEnabled
        defaultFactory.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun setSubtitleParserFactory(
        subtitleParserFactory: SubtitleParser.Factory,
    ): ExtractorsFactory {
        this.subtitleParserFactory = subtitleParserFactory
        defaultFactory.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun createExtractors(): Array<Extractor> =
        replaceMatroska(defaultFactory.createExtractors(), streamUri = null)

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> =
        replaceMatroska(defaultFactory.createExtractors(uri, responseHeaders), streamUri = uri)

    private fun replaceMatroska(extractors: Array<Extractor>, streamUri: Uri?): Array<Extractor> {
        val flags = if (transcodeTextTracks) 0 else MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA
        for (i in extractors.indices) {
            if (extractors[i] is MatroskaExtractor) {
                extractors[i] = FastStartMatroskaExtractor(
                    subtitleParserFactory = subtitleParserFactory,
                    flags = flags,
                    deferCuesSeek = deferMkvCuesSeek,
                    cuesDataSourceFactory = cuesDataSourceFactory,
                    streamUri = streamUri,
                )
            }
        }
        return extractors
    }
}
