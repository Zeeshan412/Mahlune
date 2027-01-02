package io.mahlune.ios

import io.mahlune.remoteconfig.downloadResumable
import io.mahlune.ui.vocals.SongReader
import io.mahlune.ui.vocals.SongWriter
import io.mahlune.ui.vocals.VocalEngine
import io.mahlune.ui.vocals.VocalSplitter
import io.mahlune.ui.vocals.VoiceModel
import kmpcommon.log.Logger
import kmpcommon.log.info
import kmpcommon.uri.Uri
import kmpcommon.uri.filePath
import kmphttp.KmpHttpClient
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFAudio.AVLinearPCMIsBigEndianKey
import platform.AVFAudio.AVLinearPCMIsFloatKey
import platform.AVFAudio.AVLinearPCMIsNonInterleaved
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderStatusCompleted
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.tracksWithMediaType
import platform.Accelerate.vImageConvert_Planar16FtoPlanarF
import platform.Accelerate.vImageConvert_PlanarFtoPlanar16F
import platform.Accelerate.vImage_Buffer
import platform.AudioToolbox.ExtAudioFileCreateWithURL
import platform.AudioToolbox.ExtAudioFileDispose
import platform.AudioToolbox.ExtAudioFileRef
import platform.AudioToolbox.ExtAudioFileRefVar
import platform.AudioToolbox.ExtAudioFileSetProperty
import platform.AudioToolbox.ExtAudioFileWrite
import platform.AudioToolbox.kAudioFileFlags_EraseFile
import platform.AudioToolbox.kAudioFileM4AType
import platform.AudioToolbox.kExtAudioFileProperty_ClientDataFormat
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFURLRef
import platform.CoreML.MLComputeUnitsCPUAndNeuralEngine
import platform.CoreML.MLDictionaryFeatureProvider
import platform.CoreML.MLFeatureValue
import platform.CoreML.MLModel
import platform.CoreML.MLModelConfiguration
import platform.CoreML.MLMultiArray
import platform.CoreML.MLMultiArrayDataTypeFloat16
import platform.CoreML.MLMultiArrayDataTypeFloat32
import platform.CoreML.compileModelAtURL
import platform.CoreML.create
import platform.CoreMedia.CMBlockBufferCopyDataBytes
import platform.CoreMedia.CMBlockBufferGetDataLength
import platform.CoreMedia.CMSampleBufferGetDataBuffer
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIDevice
import platform.darwin.OSStatus

/**
 * Splits songs with Apple's Core ML on the phone's neural chip. The model (UVR MDX-NET Voc FT, MIT) is fetched once and
 * checked against the hash known here; from then on nothing leaves or enters the phone for a split. iOS 16 and later.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class IosVocalEngine(
    private val client: KmpHttpClient,
    private val directory: Path,
    private val fileSystem: FileSystem,
    private val log: Logger,
) : VocalEngine {
    override val fileType get() = "m4a"

    private val compiled = directory / "voice-ft-1.mlmodelc"

    override suspend fun prepare(onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (fileSystem.exists(compiled)) return@withContext
        val packed = directory / "voice-ft-1.mlpackage"
        var before = 0L
        for (file in FILES) {
            val target = packed / file.path
            fileSystem.createDirectories(target.parent!!)
            downloadResumable(client, "$SOURCE/${file.path}", target, fileSystem, file.size, file.sha256) { done ->
                onProgress((before + done).toFloat() / FILES.sumOf { it.size })
            }
            before += file.size
        }
        currentCoroutineContext().ensureActive()
        val made = withError { error -> MLModel.compileModelAtURL(NSURL.fileURLWithPath(packed.toString()), error) }
        val from = made.path!!.toPath()
        // Moved in under its name only when whole.
        val arriving = directory / "voice-ft-1.part"
        fileSystem.deleteRecursively(arriving)
        copyAll(from, arriving)
        fileSystem.atomicMove(arriving, compiled)
        fileSystem.deleteRecursively(from)
        fileSystem.deleteRecursively(packed)
        log.info("voice model ready")
    }

    private fun copyAll(from: Path, to: Path) {
        if (fileSystem.metadata(from).isDirectory) {
            fileSystem.createDirectories(to)
            fileSystem.list(from).forEach { copyAll(it, to / it.name) }
        } else {
            fileSystem.copy(from, to)
        }
    }

    override suspend fun split(uri: String, music: Path, vocals: Path, onProgress: (Float) -> Unit) = withContext(Dispatchers.Default) {
        val context = currentCoroutineContext()
        val awake = BackgroundTime()
        try {
            val splitter = VocalSplitter(CoreMlVoice(compiled))
            val song = AppleSongReader(if (uri.startsWith("file:")) Uri.parse(uri).filePath() else uri)
            val whole = try {
                val musicFile = AppleSongWriter(music.toString())
                try {
                    val vocalsFile = AppleSongWriter(vocals.toString())
                    try {
                        splitter.split(song, musicFile, vocalsFile, onProgress) { context.isActive }
                    } finally {
                        vocalsFile.close()
                    }
                } finally {
                    musicFile.close()
                }
            } finally {
                song.close()
            }
            context.ensureActive()
            check(whole) { "split ended early" }
        } finally {
            awake.end()
        }
    }

    private class ModelFile(val path: String, val size: Long, val sha256: String)

    companion object {
        private const val SOURCE =
            "https://huggingface.co/gyoom/UVR-MDX-CoreML/resolve/aa27ab16896fdb298cdb73cceb76c950e7580c00/UVR-MDX-NET-Voc_FT.mlpackage"
        private val FILES = listOf(
            ModelFile("Manifest.json", 617, "966971d49a91cbd9d43d15e40ca61e95aac72fcfe0e0acd3ece5df9818680b34"),
            ModelFile("Data/com.apple.CoreML/model.mlmodel", 115669, "bdd6a5c0b2d3d9eae431f82a58e194c43f08cc3f9da664fdb4daa9d7c4b9bc43"),
            ModelFile("Data/com.apple.CoreML/weights/weight.bin", 33377792, "ee8aeba2251618d8248bfc3bbad49bb5d3b3ee0b6caa47182e08f2e5e3131c22"),
        )

        /** The model needs iOS 16. */
        val available: Boolean get() = (UIDevice.currentDevice.systemVersion.substringBefore('.').toIntOrNull() ?: 0) >= 16
    }
}

/** Asks iOS for the minutes it grants an app that leaves the screen; past them the split pauses until the app is back. */
private class BackgroundTime {
    private var task = UIBackgroundTaskInvalid

    init {
        task = UIApplication.sharedApplication.beginBackgroundTaskWithName("vocals") { end() }
    }

    fun end() {
        val held = task
        if (held == UIBackgroundTaskInvalid) return
        task = UIBackgroundTaskInvalid
        UIApplication.sharedApplication.endBackgroundTask(held)
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun <T : Any> withError(call: (CPointer<ObjCObjectVar<NSError?>>) -> T?): T = memScoped {
    val error = alloc<ObjCObjectVar<NSError?>>()
    call(error.ptr) ?: throw IllegalStateException("Core ML: ${error.value?.description ?: "unknown error"}")
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class CoreMlVoice(path: Path) : VoiceModel {
    private val model = withError { error ->
        // Not the graphics chip: iOS refuses it to an app that is not on the screen.
        val configuration = MLModelConfiguration().apply { computeUnits = MLComputeUnitsCPUAndNeuralEngine }
        MLModel.modelWithContentsOfURL(NSURL.fileURLWithPath(path.toString()), configuration, error)
    }
    private val input = withError { error ->
        MLMultiArray.create(
            shape = listOf(1, VocalSplitter.PLANES, VocalSplitter.BINS, VocalSplitter.FRAMES).map { NSNumber(int = it) },
            dataType = MLMultiArrayDataTypeFloat16,
            error = error,
        )
    }

    override fun voice(song: FloatArray, voice: FloatArray) = autoreleasepool {
        convert(song, input, toArray = true)
        val features = withError { error ->
            MLDictionaryFeatureProvider(mapOf<Any?, Any?>("input" to MLFeatureValue.featureValueWithMultiArray(input)), error)
        }
        val result = withError { error -> model.predictionFromFeatures(features, error) }
        val output = result.featureValueForName("output")?.multiArrayValue ?: error("the model gave no output")
        convert(voice, output, toArray = false)
    }

    /** Core ML may leave room after each row, so every row goes by the array's own strides. */
    private fun convert(values: FloatArray, array: MLMultiArray, toArray: Boolean) {
        val strides = array.strides.map { if (it is Number) it.toLong() else (it as NSNumber).longValue }
        check(strides.size == 4 && strides[3] == 1L) { "rows are not in one piece: $strides" }
        val half = array.dataType == MLMultiArrayDataTypeFloat16
        check(half || (!toArray && array.dataType == MLMultiArrayDataTypeFloat32)) { "unexpected values ${array.dataType}" }
        val base = array.dataPointer!!.reinterpret<kotlinx.cinterop.ByteVar>()
        values.usePinned { pinned ->
            for (plane in 0 until VocalSplitter.PLANES) {
                val there = base + (plane * strides[1]) * (if (half) 2 else 4)
                val here = pinned.addressOf(plane * VocalSplitter.BINS * VocalSplitter.FRAMES)
                if (!half) {
                    for (bin in 0 until VocalSplitter.BINS) {
                        val row = (there + bin * strides[2] * 4)!!.reinterpret<FloatVar>()
                        val to = (plane * VocalSplitter.BINS + bin) * VocalSplitter.FRAMES
                        for (frame in 0 until VocalSplitter.FRAMES) values[to + frame] = row[frame]
                    }
                    continue
                }
                memScoped {
                    val full = alloc<vImage_Buffer>().apply {
                        data = here
                        height = VocalSplitter.BINS.convert()
                        width = VocalSplitter.FRAMES.convert()
                        rowBytes = (VocalSplitter.FRAMES * 4).convert()
                    }
                    val halved = alloc<vImage_Buffer>().apply {
                        data = there
                        height = VocalSplitter.BINS.convert()
                        width = VocalSplitter.FRAMES.convert()
                        rowBytes = (strides[2] * 2).convert()
                    }
                    val failed = if (toArray) {
                        vImageConvert_PlanarFtoPlanar16F(full.ptr, halved.ptr, 0u)
                    } else {
                        vImageConvert_Planar16FtoPlanarF(halved.ptr, full.ptr, 0u)
                    }
                    check(failed == 0L) { "values not converted: $failed" }
                }
            }
        }
    }
}

private fun check(status: OSStatus, what: String) = check(status == 0) { "$what failed: $status" }

@OptIn(ExperimentalForeignApi::class)
private fun AudioStreamBasicDescription.pcm(channels: Int) {
    mSampleRate = VocalSplitter.RATE.toDouble()
    mFormatID = kAudioFormatLinearPCM
    mFormatFlags = kAudioFormatFlagIsFloat or kAudioFormatFlagIsPacked
    mBitsPerChannel = 32u
    mChannelsPerFrame = channels.convert()
    mFramesPerPacket = 1u
    mBytesPerFrame = (4 * channels).convert()
    mBytesPerPacket = (4 * channels).convert()
}

@OptIn(ExperimentalForeignApi::class)
private fun <T> withUrl(path: String, use: (CFURLRef?) -> T): T {
    val held = CFBridgingRetain(NSURL.fileURLWithPath(path))
    try {
        @Suppress("UNCHECKED_CAST")
        return use(held as CFURLRef?)
    } finally {
        CFBridgingRelease(held)
    }
}

/** Through AVFoundation: YouTube's songs are saved in pieces (fragmented MP4), as AVPlayer plays them. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class AppleSongReader(path: String) : SongReader {
    private val asset = AVURLAsset(uRL = NSURL.fileURLWithPath(path), options = null)
    private val output = AVAssetReaderTrackOutput(
        track = asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack ?: error("no sound in the file"),
        outputSettings = mapOf<Any?, Any?>(
            AVFormatIDKey to NSNumber(unsignedInt = kAudioFormatLinearPCM),
            AVSampleRateKey to NSNumber(double = VocalSplitter.RATE.toDouble()),
            AVNumberOfChannelsKey to NSNumber(int = 2),
            AVLinearPCMBitDepthKey to NSNumber(int = 32),
            AVLinearPCMIsFloatKey to NSNumber(bool = true),
            AVLinearPCMIsBigEndianKey to NSNumber(bool = false),
            AVLinearPCMIsNonInterleaved to NSNumber(bool = false),
        ),
    )
    private val reader = withError { error -> AVAssetReader(asset = asset, error = error) }
    override val frames: Long = CMTimeGetSeconds(asset.duration).let { if (it.isFinite() && it > 0) (it * VocalSplitter.RATE).toLong() else 0L }

    /** Read, and not yet asked for. */
    private var piece = FloatArray(0)
    private var from = 0
    private var until = 0

    init {
        reader.addOutput(output)
        check(reader.startReading()) { "reading the song: ${reader.error?.description}" }
    }

    override fun read(out: FloatArray, count: Int): Int {
        if (from == until && !next()) return 0
        val n = minOf(count * 2, until - from)
        piece.copyInto(out, 0, from, from + n)
        from += n
        return n / 2
    }

    private fun next(): Boolean = autoreleasepool {
        while (true) {
            val sample = output.copyNextSampleBuffer()
            if (sample == null) {
                check(reader.status == AVAssetReaderStatusCompleted) { "reading the song: ${reader.error?.description}" }
                return@autoreleasepool false
            }
            try {
                val block = CMSampleBufferGetDataBuffer(sample) ?: continue
                val size = CMBlockBufferGetDataLength(block).toInt()
                if (size < 8) continue
                if (piece.size < size / 4) piece = FloatArray(size / 4)
                piece.usePinned { check(CMBlockBufferCopyDataBytes(block, 0u, size.convert(), it.addressOf(0)), "copying the sound") }
                from = 0
                until = size / 4
                return@autoreleasepool true
            } finally {
                CFRelease(sample)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }

    override fun close() = reader.cancelReading()
}

@OptIn(ExperimentalForeignApi::class)
private class AppleSongWriter(path: String) : SongWriter {
    private val file: ExtAudioFileRef = memScoped {
        val aac = alloc<AudioStreamBasicDescription>().apply {
            mSampleRate = VocalSplitter.RATE.toDouble()
            mFormatID = kAudioFormatMPEG4AAC
            mFormatFlags = 0u
            mChannelsPerFrame = 2u
            mFramesPerPacket = 1024u
            mBytesPerPacket = 0u
            mBytesPerFrame = 0u
            mBitsPerChannel = 0u
        }
        val made = alloc<ExtAudioFileRefVar>()
        check(
            withUrl(path) { ExtAudioFileCreateWithURL(it, kAudioFileM4AType, aac.ptr, null, kAudioFileFlags_EraseFile, made.ptr) },
            "making the file",
        )
        val sound = alloc<AudioStreamBasicDescription>().apply { pcm(2) }
        check(
            ExtAudioFileSetProperty(made.value, kExtAudioFileProperty_ClientDataFormat, sizeOf<AudioStreamBasicDescription>().convert(), sound.ptr),
            "choosing the sound's format",
        )
        made.value!!
    }

    override fun write(sound: FloatArray, count: Int) = memScoped {
        sound.usePinned { pinned ->
            val list = alloc<AudioBufferList>()
            list.mNumberBuffers = 1u
            list.mBuffers[0].apply {
                mNumberChannels = 2u
                mDataByteSize = (count * 8).convert()
                mData = pinned.addressOf(0)
            }
            check(ExtAudioFileWrite(file, count.convert(), list.ptr), "writing the file")
        }
    }

    override fun close() {
        check(ExtAudioFileDispose(file), "finishing the file")
    }
}
