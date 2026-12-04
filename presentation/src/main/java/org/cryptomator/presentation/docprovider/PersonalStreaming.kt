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
