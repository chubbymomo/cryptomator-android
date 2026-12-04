package org.cryptomator.presentation.docprovider

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import org.cryptomator.data.documents.VaultStreams
import org.cryptomator.domain.CachedVaultFile
import org.cryptomator.domain.VaultPath
import org.cryptomator.presentation.model.CloudFileModel
import org.cryptomator.util.file.MimeTypes
import org.cryptomator.util.named
import timber.log.Timber

private val LOG = Timber.named("PersonalStreaming")

/**
 * Personal build: a streamed, read-only descriptor of [path] for another app instead of a full download into a
 * decrypted local copy, see [VaultStreams]. Null means "take upstream's path".
 */
internal fun personalStreamedDocument(context: Context, streams: VaultStreams, path: VaultPath, onUse: () -> Unit): ParcelFileDescriptor? {
	return try {
		if (!streams.shouldStream(path)) null else streams.open(path)?.toFileDescriptor(context, onUse)
	} catch (e: Exception) {
		LOG.w(e, "Streaming failed, falling back to a download")
		null
	}
}

/**
 * Personal build: tapping a video or audio file opens it in the player right away, read-only, streamed by the
 * documents provider, instead of first downloading all of it. Null for other files or if it isn't known enough to
 * stream (no document ID yet, a pending upload), which keeps upstream's download-then-open.
 */
fun personalStreamIntent(file: CloudFileModel, mimeTypes: MimeTypes): Intent? {
	val mimeType = mimeTypes.fromFilename(file.name)?.toString() ?: return null
	if (!mimeType.startsWith("video/") && !mimeType.startsWith("audio/")) {
		return null
	}
	val node = file.toCloudNode() as? CachedVaultFile ?: return null
	if (node.upload != CachedVaultFile.Upload.NONE) {
		return null
	}
	val documentId = node.documentId ?: return null
	return Intent(Intent.ACTION_VIEW).apply {
		setDataAndType(documentUri(documentId), mimeType)
		addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
	}
}

/**
 * Personal build: thumbnails are stored encrypted (see ThumbnailCipher), so the Files app gets them decrypted in
 * memory through a seekable proxy descriptor; nothing decrypted touches storage.
 */
internal fun personalThumbnailDescriptor(context: Context, thumbnail: java.io.File): android.content.res.AssetFileDescriptor {
	val jpeg = org.cryptomator.data.documents.ThumbnailCipher.read(thumbnail) ?: throw java.io.FileNotFoundException("thumbnail not readable now")
	val callback = object : android.os.ProxyFileDescriptorCallback() {
		override fun onGetSize(): Long = jpeg.size.toLong()

		override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
			if (offset >= jpeg.size) return 0
			val n = minOf(size, jpeg.size - offset.toInt())
			System.arraycopy(jpeg, offset.toInt(), data, 0, n)
			return n
		}

		override fun onRelease() {}
	}
	val descriptor = context.getSystemService(android.os.storage.StorageManager::class.java) //
		.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, thumbnailHandler)
	return android.content.res.AssetFileDescriptor(descriptor, 0, jpeg.size.toLong())
}

private val thumbnailHandler by lazy { android.os.Handler(android.os.HandlerThread("PersonalThumbnails").apply { start() }.looper) }

/**
 * Personal build: whether [name] is a video, which gets a thumbnail like an image.
 */
fun personalIsVideoName(name: String, mimeTypes: MimeTypes): Boolean = mimeTypes.fromFilename(name)?.mediatype == "video"

private var personalPrefetchedFolder: String? = null

/**
 * Personal build: the thumbnails missing on screen, followed, once per folder shown, by those of all other files in
 * the folder, so the whole folder fills in in the background (the generator works on the first ones first).
 */
fun personalWithRestOfFolder(missing: Collection<CloudFileModel>, folderPath: String, all: List<org.cryptomator.presentation.model.CloudNodeModel<*>>): ArrayList<CloudFileModel> {
	val result = ArrayList(missing)
	if (personalPrefetchedFolder != folderPath) {
		personalPrefetchedFolder = folderPath
		all.filterIsInstance<CloudFileModel>().filterTo(result) { it !in missing && it.thumbnail == null && it.toCloudNode() is CachedVaultFile }
	}
	return result
}
