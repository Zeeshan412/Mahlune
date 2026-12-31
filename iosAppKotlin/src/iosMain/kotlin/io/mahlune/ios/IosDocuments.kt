package io.mahlune.ios

import io.mahlune.ui.FileRenaming
import kmpcommon.uri.Uri
import kmpcommon.uri.filePath
import kmpcommon.uri.fileUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.Source
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeData
import platform.UniformTypeIdentifiers.UTTypeFolder
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.UniformTypeIdentifiers.UTTypePlainText
import platform.darwin.NSObject
import kotlin.coroutines.resume

/** The Files picker for documents of [types]: copies of the picked ones, for the caller to delete; empty when canceled. */
internal suspend fun pickDocuments(types: List<UTType>, several: Boolean): List<Path> =
    pick(types, several, asCopy = true).mapNotNull { it.path?.toPath() }

/** Asks for a folder and opens a new file called [name] in it; null when canceled. */
internal suspend fun iosCreateDocument(name: String): Sink? {
    val folder = pick(listOf(UTTypeFolder), several = false, asCopy = false).firstOrNull() ?: return null
    return withContext(Dispatchers.IO) {
        val path = checkNotNull(folder.path) { "picked folder has no path" }.toPath()
        // A folder outside the app's own is open to it only between these two calls.
        val scoped = folder.startAccessingSecurityScopedResource()
        try {
            val sink = FileSystem.SYSTEM.sink(freeName(path, name))
            object : Sink by sink {
                override fun close() = try {
                    sink.close()
                } finally {
                    if (scoped) folder.stopAccessingSecurityScopedResource()
                }
            }
        } catch (e: Throwable) {
            if (scoped) folder.stopAccessingSecurityScopedResource()
            throw e
        }
    }
}

/** Asks for a text or data file and opens it; null when canceled. */
internal suspend fun iosOpenDocument(): Source? {
    val file = pickDocuments(listOf(UTTypeJSON, UTTypePlainText, UTTypeData), several = false).firstOrNull() ?: return null
    return withContext(Dispatchers.IO) {
        val source = FileSystem.SYSTEM.source(file)
        object : Source by source {
            override fun close() {
                source.close()
                // The picker's own temporary copy.
                FileSystem.SYSTEM.delete(file, mustExist = false)
            }
        }
    }
}

/** Renames files in the app's own folder; [currentUri] finds one saved before an app update moved that folder. */
internal class IosFileRenaming(private val currentUri: (String) -> String) : FileRenaming {
    private val files = FileSystem.SYSTEM

    override fun nameOf(uri: String): String? = pathOf(uri).takeIf(files::exists)?.name

    override fun rename(uri: String, newName: String): String {
        val source = pathOf(uri)
        val target = checkNotNull(source.parent) / newName
        check(!files.exists(target)) { "a file named $newName already exists" }
        files.atomicMove(source, target)
        return fileUri(target.toString()).toString()
    }

    private fun pathOf(uri: String) = Uri.parse(currentUri(uri)).filePath().toPath()
}

/** [name] in [folder], numbered when it is taken. */
internal fun freeName(folder: Path, name: String): Path {
    val stem = name.substringBeforeLast('.')
    val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    return generateSequence(1) { it + 1 }
        .map { folder / if (it == 1) name else "$stem ($it)$extension" }
        .first { !FileSystem.SYSTEM.exists(it) }
}

/** Kept while the picker is up: UIKit holds its delegate weakly. */
private var pickerDelegate: PickerDelegate? = null

private suspend fun pick(types: List<UTType>, several: Boolean, asCopy: Boolean): List<NSURL> = withContext(Dispatchers.Main) {
    suspendCancellableCoroutine { continuation ->
        val host = topViewController()
        if (host == null) {
            continuation.resume(emptyList())
            return@suspendCancellableCoroutine
        }
        val delegate = PickerDelegate { urls ->
            pickerDelegate = null
            if (continuation.isActive) continuation.resume(urls)
        }
        pickerDelegate = delegate
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = asCopy)
        picker.allowsMultipleSelection = several
        picker.delegate = delegate
        host.presentViewController(picker, animated = true, completion = null)
        continuation.invokeOnCancellation {
            pickerDelegate = null
        }
    }
}

private class PickerDelegate(private val onDone: (List<NSURL>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onDone(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onDone(emptyList())
    }
}
