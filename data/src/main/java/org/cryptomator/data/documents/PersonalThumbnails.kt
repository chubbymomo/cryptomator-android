package org.cryptomator.data.documents

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import org.cryptomator.cryptolib.api.Cryptor
import org.cryptomator.cryptolib.common.DecryptingReadableByteChannel
import org.cryptomator.cryptolib.common.EncryptingWritableByteChannel
import org.cryptomator.data.cloud.crypto.Cryptors
import org.cryptomator.data.db.entities.DocumentMetadataEntity
import org.cryptomator.domain.Vault
import org.cryptomator.domain.VaultPath
import org.cryptomator.domain.repository.VaultRepository
import org.cryptomator.util.named
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import timber.log.Timber

private val LOG = Timber.named("PersonalThumbnails")

/**
 * Personal build: thumbnails are stored encrypted with their vault's own key (Cryptomator's file format, via
 * cryptolib), so they can't be read while the vault is locked. Thumbnails written before this, in the clear, are
 * deleted once, and made again when they are next shown.
 */
@Singleton
class ThumbnailCipher @Inject constructor(context: Context, private val cryptors: Cryptors, private val vaultRepository: VaultRepository, private val streams: Provider<VaultStreams>) {

	private val directory = File(context.noBackupFilesDir, ThumbnailStore.DIRECTORY_NAME)

	private val vaults = ConcurrentHashMap<Long, Vault>()

	init {
		val marker = File(directory, MARKER)
		if (!marker.exists()) {
			directory.mkdirs()
			directory.listFiles { f -> f.isFile && f.name != MARKER }?.forEach { it.delete() }
			marker.createNewFile()
		}
		instance = this
	}

	/**
	 * [jpeg] encrypted for vault [vaultId], or null if that vault is locked.
	 */
	fun encrypt(vaultId: Long, jpeg: ByteArray): ByteArray? {
		val cryptor = cryptor(vaultId) ?: return null
		val out = ByteArrayOutputStream(jpeg.size + 1024)
		EncryptingWritableByteChannel(Channels.newChannel(out), cryptor).use { it.write(ByteBuffer.wrap(jpeg)) }
		return out.toByteArray()
	}

	/**
	 * The JPEG in [thumbnail], a file of the thumbnail store, or null if its vault is locked or it can't be read.
	 */
	fun decrypt(thumbnail: File): ByteArray? {
		val vaultId = thumbnail.name.substringBefore('_').toLongOrNull() ?: return null
		val cryptor = cryptor(vaultId) ?: return null
		return try {
			val out = ByteArrayOutputStream()
			DecryptingReadableByteChannel(Channels.newChannel(thumbnail.inputStream()), cryptor, true).use { channel ->
				val buffer = ByteBuffer.allocate(64 * 1024)
				while (channel.read(buffer) > 0) {
					buffer.flip()
					out.write(buffer.array(), 0, buffer.remaining())
					buffer.clear()
				}
			}
			out.toByteArray()
		} catch (e: Exception) {
			LOG.w(e, "Can't decrypt thumbnail ${thumbnail.name}")
			null
		}
	}

	fun streams(): VaultStreams = streams.get()

	private fun cryptor(vaultId: Long): Cryptor? {
		return try {
			val vault = vaults[vaultId] ?: vaultRepository.load(vaultId).also { vaults[vaultId] = it }
			cryptors.unlockedVault(vault)?.let { cryptors[it].get() }
		} catch (e: Exception) {
			null
		}
	}

	companion object {

		private const val MARKER = ".personal-encrypted-v1"

		@Volatile
		var instance: ThumbnailCipher? = null
			private set

		/**
		 * The decrypted JPEG of a stored thumbnail, null if it can't be read now (e.g. locked vault).
		 */
		@JvmStatic
		fun read(thumbnail: File): ByteArray? = instance?.decrypt(thumbnail)
	}
}

/**
 * [jpeg] as the thumbnail store writes it: encrypted with its vault's key, or null (nothing is written) if that isn't
 * possible right now, e.g. the cipher isn't created yet or the vault is locked. Never the cleartext.
 */
internal fun personalSealed(metadata: DocumentMetadataEntity, jpeg: ByteArray): ByteArray? {
	return ThumbnailCipher.instance?.encrypt(metadata.vaultId, jpeg)
}

/**
 * Personal build: videos get thumbnails too.
 */
fun personalIsVideo(metadata: DocumentMetadataEntity): Boolean = metadata.mimeType?.startsWith("video/") == true

fun personalHasPreview(metadata: DocumentMetadataEntity): Boolean = metadata.isImage || personalIsVideo(metadata)

/**
 * A JPEG thumbnail of the video at [path], from a frame about a second in, read by streaming only the parts the
 * decoder needs (see [VaultStreams]) instead of downloading the video. Null if it can't be made.
 */
internal fun personalVideoThumbnail(path: VaultPath): ByteArray? {
	val stream = ThumbnailCipher.instance?.streams()?.open(path) ?: return null
	val retriever = MediaMetadataRetriever()
	return try {
		retriever.setDataSource(object : MediaDataSource() {
			override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
				if (position >= stream.size) return -1
				return stream.read(position, size, buffer, offset)
			}

			override fun getSize(): Long = stream.size

			override fun close() {}
		})
		val frame = retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
			?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
			?: return null
		val scale = VIDEO_THUMBNAIL_SIZE.toFloat() / minOf(frame.width, frame.height)
		val scaled = if (scale < 1f) Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt(), (frame.height * scale).toInt(), true) else frame
		ByteArrayOutputStream().use { out ->
			if (scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)) out.toByteArray() else null
		}
	} catch (e: Exception) {
		LOG.i(e, "No video thumbnail")
		null
	} finally {
		retriever.release()
		stream.close()
	}
}

private const val VIDEO_THUMBNAIL_SIZE = 384
internal const val PERSONAL_THUMBNAIL_WORKERS = 6

/**
 * A JPEG thumbnail of the image at [path], read through a stream (see [VaultStreams]) instead of the app's download
 * queue: that runs two transfers at a time and asks the cloud about each file first, so a folder of photos filled in
 * slowly. Null if it can't be made this way; the caller then falls back to the usual download.
 */
internal fun personalImageThumbnail(path: VaultPath): ByteArray? {
	val stream = ThumbnailCipher.instance?.streams()?.open(path, verified = false) ?: return null
	return try {
		val orientation = try {
			ExifInterface(StreamInput(stream)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
		} catch (e: Exception) {
			ExifInterface.ORIENTATION_NORMAL
		}
		val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		BitmapFactory.decodeStream(StreamInput(stream), null, bounds)
		if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
		var sampleSize = 1
		while (minOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= IMAGE_THUMBNAIL_SIZE) {
			sampleSize *= 2
		}
		val bitmap = BitmapFactory.decodeStream(StreamInput(stream), null, BitmapFactory.Options().apply { inSampleSize = sampleSize }) ?: return null
		val upright = upright(bitmap, orientation)
		val opaque = if (!upright.hasAlpha()) upright else Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888).apply {
			eraseColor(Color.WHITE)
			Canvas(this).drawBitmap(upright, 0f, 0f, null)
		}
		ByteArrayOutputStream().use { out ->
			if (opaque.compress(Bitmap.CompressFormat.JPEG, 85, out)) out.toByteArray() else null
		}
	} catch (e: Exception) {
		LOG.i(e, "No streamed thumbnail, falling back to a download")
		null
	} catch (e: OutOfMemoryError) {
		null
	} finally {
		stream.close()
	}
}

private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
	val matrix = Matrix()
	when (orientation) {
		ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
		ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
		ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
		ExifInterface.ORIENTATION_TRANSPOSE -> matrix.apply { postRotate(90f); postScale(-1f, 1f) }
		ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
		ExifInterface.ORIENTATION_TRANSVERSE -> matrix.apply { postRotate(-90f); postScale(-1f, 1f) }
		ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
		else -> return bitmap
	}
	return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

/**
 * A [VaultStream] from its start, for decoders that want an InputStream. Each pass makes a new one; parts already
 * fetched are read from the stream's cache.
 */
internal class StreamInput(private val stream: VaultStream) : InputStream() {

	private var position = 0L

	override fun read(): Int {
		val one = ByteArray(1)
		return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
	}

	override fun read(b: ByteArray, off: Int, len: Int): Int {
		if (len == 0) return 0
		val n = stream.read(position, len, b, off)
		if (n <= 0) return -1
		position += n
		return n
	}

	override fun skip(n: Long): Long {
		val skipped = minOf(n, stream.size - position).coerceAtLeast(0)
		position += skipped
		return skipped
	}

	override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), stream.size - position).toInt()
}

private const val IMAGE_THUMBNAIL_SIZE = 256
