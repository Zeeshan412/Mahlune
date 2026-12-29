package io.mahlune.ios

import androidx.compose.ui.unit.IntSize
import io.mahlune.download.DownloadPipeline
import io.mahlune.download.DownloadTask
import io.mahlune.imageloader.DecodedImage
import io.mahlune.imageloader.ImageFetcher
import io.mahlune.imageloader.ImageLoadException
import io.mahlune.imageloader.ImageScale
import io.mahlune.imageloader.Retention
import io.mahlune.imageloader.decodeScaled
import io.mahlune.mediascanner.DocumentInfo
import io.mahlune.mediascanner.FileSystemDocumentsProvider
import io.mahlune.mediascanner.FlacTags
import io.mahlune.mediascanner.MediaMetadataExtractor
import io.mahlune.mediascanner.MediaScanner
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.model.BucketDraft
import io.mahlune.mediastore.model.MediaItemDraft
import io.mahlune.mediastore.model.MediaStoreItem
import io.mahlune.settings.SettingsStore
import io.mahlune.ui.ScanResult
import io.mahlune.ui.YoutubeArt
import io.mahlune.ui.fallbackArtBitmap
import io.mahlune.ui.registerCompletedDownload
import kmpcommon.log.Logger
import kmpcommon.uri.Uri
import kmpcommon.uri.canonical
import kmpcommon.uri.filePath
import kmpcommon.uri.fileUri
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataCommonKeyAlbumName
import platform.AVFoundation.AVMetadataCommonKeyArtist
import platform.AVFoundation.AVMetadataCommonKeyArtwork
import platform.AVFoundation.AVMetadataCommonKeyTitle
import platform.AVFoundation.AVMetadataItem
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.commonKey
import platform.AVFoundation.commonMetadata
import platform.AVFoundation.dataValue
import platform.AVFoundation.duration
import platform.AVFoundation.stringValue
import platform.AVFoundation.tracksWithMediaType
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeAudio
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * The on-device library: every audio file under [documents], the app's own folder, which holds the downloads
 * and the files picked with [importFiles].
 */
internal class IosLibrary(
    private val store: BetterMediaStore,
    private val documents: Path,
    private val downloads: Path,
    private val settings: SettingsStore,
    private val logger: Logger,
) {
    private val fileSystem = FileSystem.SYSTEM
    private val scanner = MediaScanner.create(store, FileSystemDocumentsProvider(fileSystem), IosMetadataExtractor(store))
    private val rootUri = fileUri(documents.toString()).canonical()

    /**
     * Picks audio files, copies them into the app's Music folder and indexes them. Null when the pick was
     * canceled.
     */
    suspend fun importFiles(onProgress: (Int) -> Unit): ScanResult? {
        val picked = pickAudioFiles()
        if (picked.isEmpty()) return null
        withContext(Dispatchers.IO) {
            val music = documents / "Music"
            fileSystem.createDirectories(music)
            for (source in picked) {
                val target = music / source.name
                // The same file again is one song, not two.
                val known = fileSystem.metadataOrNull(target)
                if (known == null || known.size != fileSystem.metadata(source).size) {
                    fileSystem.copy(source, freeName(music, source.name, taken = known != null))
                }
                // The picker's own temporary copy.
                fileSystem.delete(source, mustExist = false)
            }
        }
        return rescan(null, onProgress)
    }

    /** Re-reads [folderUri], or the whole folder when null. */
    suspend fun rescan(folderUri: String?, onProgress: (Int) -> Unit): ScanResult {
        val progress = scanner.scan(folderUri?.let(Uri::parse) ?: rootUri).onEach { onProgress(it.scanned) }.last()
        progress.errors.forEach { logger.log(Logger.Level.WARN, "scan error at ${it.uri}", it.cause) }
        return ScanResult.Done(progress.scanned, progress.added, progress.updated, progress.deleted, progress.errors.size)
    }

    /**
     * Brings the library up to date with the files. An app update can move the app's folder, so rows of a
     * former one are pointed at the current one first: they keep their names, covers and playlists.
     */
    suspend fun start() {
        val formerRoots = store.childBuckets(null).filter { it.uri != rootUri }
        if (formerRoots.isNotEmpty()) {
            for (item in store.allItems()) {
                val moved = movedFile(item.uri) ?: continue
                store.relocateItem(item.id, moved)
            }
        }
        rescan(null) {}
        formerRoots.forEach { store.deleteBucket(it.id) }
    }

    /**
     * Files a finished download under the downloads folder, registered anew each time: a scan drops an empty
     * folder. The row comes from what the download knows, as the raw file has no tags.
     */
    suspend fun addDownload(task: DownloadTask, result: DownloadPipeline.Result) {
        val root = store.upsertBucket(BucketDraft(uri = rootUri, name = documents.name))
        store.upsertBucket(BucketDraft(uri = fileUri(downloads.toString()), name = downloads.name, parentId = root.id))
        registerCompletedDownload(store, settings, scanner = null, task, result)
    }

    /** [uri] in the app's folder of today, for one saved before an update moved it. */
    fun currentUri(uri: String): String = Uri.parse(uri).let { (movedFile(it) ?: it).toString() }

    suspend fun delete(item: MediaStoreItem) = withContext(Dispatchers.IO) {
        fileSystem.delete(item.uri.filePath().toPath(), mustExist = false)
    }

    private fun movedFile(uri: Uri): Uri? {
        val path = uri.filePath()
        if (path.startsWith("$documents/")) return null
        val inside = path.substringAfter("/Documents/", "")
        if (inside.isEmpty()) return null
        val candidate = documents.resolve(inside)
        return if (fileSystem.exists(candidate)) fileUri(candidate.toString()) else null
    }

    private fun freeName(folder: Path, name: String, taken: Boolean): Path {
        if (!taken) return folder / name
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(2) { it + 1 }.map { folder / "$stem ($it)$extension" }.first { !fileSystem.exists(it) }
    }
}

/** Tags through AVFoundation; FLAC's through [FlacTags], as AVFoundation has none for it. */
@OptIn(ExperimentalForeignApi::class)
private class IosMetadataExtractor(private val store: BetterMediaStore) : MediaMetadataExtractor {
    override suspend fun extract(file: DocumentInfo.File): MediaItemDraft? = withContext(Dispatchers.IO) {
        val path = file.uri.filePath()
        val asset = AVURLAsset(uRL = NSURL.fileURLWithPath(path), options = null)
        val hasVideo = asset.tracksWithMediaType(AVMediaTypeVideo).isNotEmpty()
        // Nothing AVPlayer can play: Opus/WebM/Ogg and damaged files stay out of the library.
        if (!hasVideo && asset.tracksWithMediaType(AVMediaTypeAudio).isEmpty()) return@withContext null
        val flac = flacTags(path, withPicture = true)
        val metadata = asset.commonMetadata.filterIsInstance<AVMetadataItem>()
        fun tag(key: String?): String? =
            metadata.firstOrNull { it.commonKey == key }?.stringValue?.takeIf { it.isNotBlank() }
        val hasCover = flac?.picture != null || metadata.any { it.commonKey == AVMetadataCommonKeyArtwork }
        // A download carries no tags: its row, written when it finished, or its file name knows the song.
        val known = store.findItemByUri(file.uri)
        val named = DOWNLOAD_NAME.find(file.name)
        val seconds = CMTimeGetSeconds(asset.duration)
        MediaItemDraft(
            uri = file.uri,
            title = flac?.get("title") ?: tag(AVMetadataCommonKeyTitle) ?: known?.title
                ?: named?.groupValues?.get(1) ?: file.name.substringBeforeLast('.'),
            mimeType = file.mimeType,
            fileSize = file.size,
            lastModified = file.lastModified,
            artist = flac?.get("artist") ?: tag(AVMetadataCommonKeyArtist) ?: known?.artist,
            album = flac?.get("album") ?: tag(AVMetadataCommonKeyAlbumName) ?: known?.album,
            genre = flac?.get("genre") ?: known?.genre,
            trackNumber = flac?.get("tracknumber")?.substringBefore('/')?.trim()?.toIntOrNull() ?: known?.trackNumber,
            year = flac?.get("date")?.take(4)?.toIntOrNull() ?: known?.year,
            durationMs = if (seconds.isFinite() && seconds > 0) (seconds * 1000).toLong() else known?.durationMs,
            audioCodec = if (flac != null) "flac" else known?.audioCodec,
            videoCodec = if (hasVideo) known?.videoCodec ?: "video" else null,
            thumbnailStreamIndex = if (hasCover) 0 else null,
            youtubeVid = known?.youtubeVid ?: named?.groupValues?.get(2),
            loudnessGainDb = known?.loudnessGainDb,
        )
    }

    private companion object {
        /** `Title-videoId.m4a`, as the downloader names a file. */
        val DOWNLOAD_NAME = Regex("^(.+)-([a-zA-Z0-9_-]{11})\\.m4a$")
    }
}

private fun flacTags(path: String, withPicture: Boolean): FlacTags? =
    if (!path.endsWith(".flac", ignoreCase = true)) null else FileSystem.SYSTEM.read(path.toPath()) { FlacTags.read(this, withPicture) }

/**
 * The `art:` urls of library items on iOS, where there is no ffmpeg to extract covers: the file's own cover, else its
 * video's thumbnail, else the drawn stand-in.
 */
internal fun iosLocalArtFetcher(store: BetterMediaStore, youtubeArt: YoutubeArt, logger: Logger): ImageFetcher =
    ImageFetcher { uri, size, scale ->
        if (uri.scheme?.toString() != "art") return@ImageFetcher null
        try {
            loadArt(uri, store, youtubeArt, size, scale)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val lasting = (e as? ImageLoadException)?.reason == ImageLoadException.Reason.NotFound
            logger.log(if (lasting) Logger.Level.DEBUG else Logger.Level.WARN, "art failed, fallback art shown: $uri", e)
            val bitmap = withContext(Dispatchers.Default) { fallbackArtBitmap(uri.toString(), size.width, size.height) }
            DecodedImage(bitmap, bitmap.width, bitmap.height, if (lasting) Retention.Memory else Retention.None)
        }
    }

private suspend fun loadArt(uri: Uri, store: BetterMediaStore, youtubeArt: YoutubeArt, size: IntSize, scale: ImageScale): DecodedImage {
    val id = uri.path.toString().substringAfterLast('/')
    if (uri.authority?.toString() == "yt") return youtubeArt.load(id, size, scale)
    val item = id.toLongOrNull()?.let { store.findItem(it) }
    val file = item?.uri ?: uri.queryParamValue("uri")?.let { Uri.parse(it.toString()) }
    val cover = file?.let { withContext(Dispatchers.IO) { embeddedCover(it.filePath()) } }
    val videoId = item?.youtubeVid
    return when {
        cover != null -> decodeScaled(cover, size, scale)
        videoId != null -> youtubeArt.load(videoId, size, scale)
        else -> throw ImageLoadException(ImageLoadException.Reason.NotFound, "no artwork source: $uri")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun embeddedCover(path: String): ByteArray? {
    flacTags(path, withPicture = true)?.picture?.let { return it.toByteArray() }
    return AVURLAsset(uRL = NSURL.fileURLWithPath(path), options = null).commonMetadata
        .filterIsInstance<AVMetadataItem>()
        .firstOrNull { it.commonKey == AVMetadataCommonKeyArtwork }
        ?.dataValue?.toByteString()?.toByteArray()
}

/** Kept while the picker is up: UIKit holds its delegate weakly. */
private var pickerDelegate: AudioPickerDelegate? = null

private suspend fun pickAudioFiles(): List<Path> = withContext(Dispatchers.Main) {
    suspendCancellableCoroutine { continuation ->
        val host = topViewController()
        if (host == null) {
            continuation.resume(emptyList())
            return@suspendCancellableCoroutine
        }
        val delegate = AudioPickerDelegate { urls ->
            pickerDelegate = null
            if (continuation.isActive) continuation.resume(urls.mapNotNull { it.path?.toPath() })
        }
        pickerDelegate = delegate
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeAudio), asCopy = true)
        picker.allowsMultipleSelection = true
        picker.delegate = delegate
        host.presentViewController(picker, animated = true, completion = null)
        continuation.invokeOnCancellation {
            pickerDelegate = null
        }
    }
}

private class AudioPickerDelegate(private val onDone: (List<NSURL>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onDone(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onDone(emptyList())
    }
}
